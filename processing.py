"""Image processing: find the bushings of the stacking jig.

The jig holds a metal bushing in a white plastic ring. Two circles are
reported for each bushing:

    face  - the outer edge of the flat metal face. The disc inside it is the
            region of interest (ROI).
    ring  - the outline of the white plastic ring around it.

A bushing is only reported when both are found and their centres agree. From
straight above they nearly do; a large offset means the bushing is seen at an
angle.

Other edges are only used inside the detector, to make sure a face really
belongs to a bushing: the bore (hidden once a ferrite is in), the rim around
it, and the dark gap between the face and the plastic.

The face is 5 mm across and the ring outline 8 mm. That gives the image
scale, separately for each because they are at different heights.

detect_bushings() returns every bushing in the frame. No UI dependency.
"""

from dataclasses import dataclass

import cv2
import numpy as np

# Known sizes. The face (the ROI) is 5 mm across, the outline of the white
# plastic ring 8 mm. The ring sits higher than the face, so it is closer to the
# lens and has its own image scale.
FACE_DIAMETER_MM = 5.0
RING_DIAMETER_MM = 8.0

# Radii relative to the bore, measured on captures.
BOSS_RATIO = 1.36
FACE_RATIO = 2.36
RATIO_TOLERANCE = 0.04
# Where the plastic starts, relative to the face: 1.12 seen from far, 1.14 from near.
GAP_RATIO = 1.13
GAP_TOLERANCE = 0.045
# The outline of the plastic ring is looked for between these multiples of the
# face radius (it was at 1.85 - 2.03 in the far view).
RING_SEARCH = (1.4, 2.4)
RING_MIN_INLIER_RATIO = 0.4  # the outline is not a full circle: it has three notches
RING_POINT_TOLERANCE = 0.035  # and not exactly round either; share of its radius
# Largest distance between the centres of the face and the ring outline, as a
# share of the face radius. Seen from straight above it is about 0.1 (the ring
# is higher than the face); seen at an angle it grows, and then it is not reported.
MAX_CENTER_OFFSET = 0.2

# Seed search: edge pixels of a quarter-size image vote for circle centres.
SEED_SCALE = 0.25
SEED_MIN_GRADIENT = 12.0  # Sobel magnitude; weaker pixels do not vote
SEED_EDGE_SHARE = 0.06  # at most this share of the pixels votes (the strongest ones)
SEED_MIN_RADIUS = 5  # in seed-image px
SEED_MAX_RADIUS = 135
SEED_RADIUS_STEP = 2  # the votes are blurred afterwards, so every radius is not needed
SEED_MIN_SHARE = 0.25  # a peak must reach this share of the best peak
# Seed-image px between two peaks. Small on purpose: the plastic ring sits higher
# than the metal face, so from the side their centres are a few pixels apart and
# both must stay candidates.
SEED_SPACING = 3
MAX_SEEDS = 12

ANGLES = 360
PROFILE_ANGLE_STEP = 4  # the radial profile is the median over every 4th ray
GRADIENT_SPAN = 2  # radial gradient is p[r + span] - p[r - span]
MIN_EDGE_STRENGTH = 4.0  # gray levels; weaker than this is not an edge
MIN_FACE_RADIUS = 40  # px
REFINE_WINDOW = 0.10  # search each ray within +-10% of the expected radius
GAP_WINDOW = 0.06  # narrower, so the search stays between the face and the plastic
MIN_INLIER_RATIO = 0.5
RECENTER_DISTANCE = 2.0  # px

COLORS = {"face": (255, 128, 0), "ring": (255, 255, 255)}


@dataclass
class Circle:
    name: str
    cx: float
    cy: float
    r: float
    quality: float  # share of the rays whose edge point lies on the fitted circle


@dataclass
class Bushing:
    face: Circle  # the ROI
    ring: Circle  # outline of the white plastic ring
    score: float  # summed edge strength of the edges the match is based on

    @property
    def mm_per_px(self) -> float:
        """Image scale on the face, where the ROI is."""
        return FACE_DIAMETER_MM / (2 * self.face.r)

    @property
    def ring_mm_per_px(self) -> float:
        """Image scale on top of the plastic ring."""
        return RING_DIAMETER_MM / (2 * self.ring.r)

    @property
    def circles(self) -> list[Circle]:
        return [self.ring, self.face]


def _parabola_shift(before: float, peak: float, after: float) -> float:
    """Offset of the top of a parabola through three neighbouring values, in -0.5..0.5."""
    curve = before - 2 * peak + after
    return float(np.clip(0.5 * (before - after) / curve, -0.5, 0.5)) if curve < 0 else 0.0


def _seed_centers(gray: np.ndarray) -> list[tuple[float, float]]:
    """Likely circle centres, best first.

    Every edge pixel votes along its gradient direction, at all radii, for
    where a circle centre could be. Concentric circles vote for the same
    point, so a bushing gives a strong peak whichever of its circles are
    visible. This does not depend on the bore.
    """
    small = cv2.resize(gray, None, fx=SEED_SCALE, fy=SEED_SCALE, interpolation=cv2.INTER_AREA)
    small = cv2.GaussianBlur(small, (3, 3), 0).astype(np.float32)
    height, width = small.shape
    gx = cv2.Sobel(small, cv2.CV_32F, 1, 0)
    gy = cv2.Sobel(small, cv2.CV_32F, 0, 1)
    magnitude = np.hypot(gx, gy)
    threshold = max(SEED_MIN_GRADIENT, float(np.quantile(magnitude, 1 - SEED_EDGE_SHARE)))
    ys, xs = np.nonzero(magnitude >= threshold)
    if len(xs) == 0:
        return []
    ux = gx[ys, xs] / magnitude[ys, xs]
    uy = gy[ys, xs] / magnitude[ys, xs]

    # All radii at once, on both sides of the edge (the centre can be on either).
    steps = np.arange(SEED_MIN_RADIUS, SEED_MAX_RADIUS + 1, SEED_RADIUS_STEP, dtype=np.float32)
    steps = np.concatenate((steps, -steps))[:, None]
    vx = np.rint(xs + steps * ux).astype(np.int32).ravel()
    vy = np.rint(ys + steps * uy).astype(np.int32).ravel()
    inside = (vx >= 0) & (vx < width) & (vy >= 0) & (vy < height)
    votes = np.bincount(vy[inside] * width + vx[inside], minlength=height * width)
    votes = cv2.blur(votes.reshape(height, width).astype(np.float32), (3, 3))

    centers = []
    best = float(votes.max())
    for _ in range(MAX_SEEDS):
        _, peak, _, (px, py) = cv2.minMaxLoc(votes)
        if peak <= 0 or peak < SEED_MIN_SHARE * best:
            break
        # A parabola through the peak and its two neighbours, per axis, gives a
        # centre finer than one seed pixel. A wider average would be pulled
        # towards a neighbouring peak.
        cx, cy = float(px), float(py)
        if 0 < px < width - 1:
            cx += _parabola_shift(votes[py, px - 1], peak, votes[py, px + 1])
        if 0 < py < height - 1:
            cy += _parabola_shift(votes[py - 1, px], peak, votes[py + 1, px])
        # Seed pixel i covers frame pixels i / scale .. (i + 1) / scale - 1.
        centers.append(((cx + 0.5) / SEED_SCALE - 0.5, (cy + 0.5) / SEED_SCALE - 0.5))
        cv2.circle(votes, (px, py), SEED_SPACING, 0.0, -1)
    return centers


def _radial_gradient(
    gray: np.ndarray, cx: float, cy: float, limit: float | None = None
) -> np.ndarray:
    """Gradient along the radius. Rows are angles, columns are radii in px.

    limit is how far out to look; by default as far as the frame goes.
    """
    height, width = gray.shape
    max_radius = int(min(max(cx, width - cx), max(cy, height - cy)))
    if limit is not None:
        max_radius = max(min(max_radius, int(limit)), 2 * GRADIENT_SPAN + 2)
    polar = cv2.warpPolar(
        gray, (max_radius, ANGLES), (cx, cy), max_radius, cv2.WARP_POLAR_LINEAR | cv2.INTER_LINEAR
    ).astype(np.float32)
    gradient = np.zeros_like(polar)
    gradient[:, GRADIENT_SPAN:-GRADIENT_SPAN] = (
        polar[:, 2 * GRADIENT_SPAN :] - polar[:, : -2 * GRADIENT_SPAN]
    )
    return gradient


def _match_pattern(profile: np.ndarray) -> tuple[float, int]:
    """Find the face radius that has the other edges of a bushing around it.

    The face edge goes bright -> dark outwards; the gap, bore and boss edges
    go dark -> bright. The face needs support from the gap edge, or from the
    bore and boss edges together. Returns (score, face radius); score is 0
    when nothing matches.
    """

    def strongest(center: float, tolerance: float) -> float:
        low = int(center * (1 - tolerance))
        high = int(center * (1 + tolerance)) + 1
        value = float(profile[low:high].max())
        return value if value >= MIN_EDGE_STRENGTH else 0.0

    best = (0.0, 0)
    last = int(len(profile) / (GAP_RATIO * (1 + GAP_TOLERANCE))) - 1
    for radius in range(MIN_FACE_RADIUS, last):
        face = -float(profile[radius])
        if face < MIN_EDGE_STRENGTH:
            continue
        gap = strongest(radius * GAP_RATIO, GAP_TOLERANCE)
        bore = strongest(radius / FACE_RATIO, RATIO_TOLERANCE)
        boss = strongest(radius * BOSS_RATIO / FACE_RATIO, RATIO_TOLERANCE)
        inner = bore + boss if bore and boss else 0.0
        if not gap and not inner:
            continue
        score = face + gap + inner
        if score > best[0]:
            best = (score, radius)
    return best


def _fit_circle(xs: np.ndarray, ys: np.ndarray) -> tuple[float, float, float]:
    """Least-squares circle through the points."""
    a = np.column_stack((xs, ys, np.ones_like(xs)))
    b = xs * xs + ys * ys
    (p, q, c), *_ = np.linalg.lstsq(a, b, rcond=None)
    cx, cy = p / 2, q / 2
    return cx, cy, float(np.sqrt(c + cx * cx + cy * cy))


def _refine(
    gradient: np.ndarray,
    cx: float,
    cy: float,
    radius: float,
    sign: int,
    name: str,
    window_size: float = REFINE_WINDOW,
) -> Circle | None:
    """Take the strongest edge on every ray near the radius and fit a circle."""
    low = int(radius * (1 - window_size))
    high = int(radius * (1 + window_size)) + 1
    return _fit_edge(gradient, cx, cy, low, high, sign, name)


def _fit_edge(
    gradient: np.ndarray,
    cx: float,
    cy: float,
    low: int,
    high: int,
    sign: int,
    name: str,
    min_inlier_ratio: float = MIN_INLIER_RATIO,
    rounds: int = 2,
    point_tolerance: float = 0.02,
) -> Circle | None:
    """Fit a circle to the strongest edge found on every ray between two radii.

    The circle gets its own centre, so it does not have to be concentric
    with the point the rays start from.
    """
    low = max(low, 1)
    high = min(high, gradient.shape[1] - 1)
    if high <= low:
        return None
    window = sign * gradient[:, low:high]
    # Only local peaks count. Without this the slope of a stronger neighbouring
    # edge wins at the end of the window (the boss edge next to a small bore).
    is_peak = (window >= sign * gradient[:, low - 1 : high - 1]) & (
        window >= sign * gradient[:, low + 1 : high + 1]
    )
    window = np.where(is_peak, window, -np.inf)
    radii = window.argmax(axis=1) + low
    strength = window.max(axis=1)

    keep = strength >= MIN_EDGE_STRENGTH
    angles = np.arange(ANGLES) * (2 * np.pi / ANGLES)
    xs = cx + radii * np.cos(angles)
    ys = cy + radii * np.sin(angles)

    fit = None
    for _ in range(rounds):  # fit, drop the points that are off the circle, fit again
        if keep.sum() < ANGLES * min_inlier_ratio:
            return None
        fit = _fit_circle(xs[keep], ys[keep])
        residual = np.abs(np.hypot(xs - fit[0], ys - fit[1]) - fit[2])
        keep &= residual < max(2.0, point_tolerance * fit[2])
    if keep.sum() < ANGLES * min_inlier_ratio:
        return None
    return Circle(name, fit[0], fit[1], fit[2], float(keep.sum()) / ANGLES)


def _fit_bushing(
    blurred: np.ndarray, cx: float, cy: float, limit: float | None = None
) -> Bushing | None:
    """Fit a bushing around a candidate centre, looking out to limit px."""
    gradient = _radial_gradient(blurred, cx, cy, limit)
    score, radius = _match_pattern(np.median(gradient[::PROFILE_ANGLE_STEP], axis=0))
    if score == 0:
        return None

    # A blob centre can be a few pixels off, which smears the profile.
    # Look again from the centre of the face circle.
    first = _refine(gradient, cx, cy, radius, -1, "face")
    if first is not None and np.hypot(first.cx - cx, first.cy - cy) > RECENTER_DISTANCE:
        cx, cy = first.cx, first.cy
        gradient = _radial_gradient(blurred, cx, cy, limit)
        score, radius = _match_pattern(np.median(gradient[::PROFILE_ANGLE_STEP], axis=0))
        if score == 0:
            return None

    face = _refine(gradient, cx, cy, radius, -1, "face")
    if face is None:
        return None
    gap = _refine(gradient, cx, cy, radius * GAP_RATIO, +1, "gap", GAP_WINDOW)
    bore = _refine(gradient, cx, cy, radius / FACE_RATIO, +1, "bore")
    if gap is None and bore is None:
        return None  # the face alone is not enough to call it a bushing

    # Outline of the plastic: the white -> dark edge further out. It has
    # notches and is not centred on the face, hence the looser fit.
    ring = _fit_edge(
        gradient, cx, cy, int(face.r * RING_SEARCH[0]), int(face.r * RING_SEARCH[1]), -1, "ring",
        RING_MIN_INLIER_RATIO, rounds=4, point_tolerance=RING_POINT_TOLERANCE,
    )
    if ring is None:
        return None  # both circles are needed
    if np.hypot(ring.cx - face.cx, ring.cy - face.cy) > MAX_CENTER_OFFSET * face.r:
        return None  # seen at too much of an angle
    height, width = blurred.shape[:2]
    if (
        ring.cx - ring.r < 0 or ring.cy - ring.r < 0
        or ring.cx + ring.r > width - 1 or ring.cy + ring.r > height - 1
    ):
        return None  # cut off by the edge of the frame
    return Bushing(face, ring, score)


def _prepare(frame: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY) if frame.ndim == 3 else frame
    return gray, cv2.GaussianBlur(gray, (5, 5), 0)


def detect_bushings(frame: np.ndarray) -> list[Bushing]:
    """Search the whole frame. Returns every bushing, ordered left to right."""
    gray, blurred = _prepare(frame)

    found = []
    for cx, cy in _seed_centers(gray):
        bushing = _fit_bushing(blurred, cx, cy)
        if bushing is not None:
            found.append(bushing)

    # Several seeds can land on the same bushing; keep the strongest match.
    found.sort(key=lambda b: b.score, reverse=True)
    bushings = []
    for candidate in found:
        overlaps = any(
            np.hypot(candidate.face.cx - b.face.cx, candidate.face.cy - b.face.cy)
            < candidate.face.r + b.face.r
            for b in bushings
        )
        if not overlaps:
            bushings.append(candidate)
    bushings.sort(key=lambda b: (b.face.cx, b.face.cy))
    return bushings


class BushingTracker:
    """Detects bushings in a video stream.

    Searching the whole frame is slow, so most frames only confirm the
    bushings of the previous frame where they were. The whole frame is
    searched when one of them is lost, and regularly anyway to pick up
    bushings that have come into view. While there is no bushing at all,
    only some of the frames are searched.
    """

    FULL_SEARCH_EVERY = 15  # frames
    IDLE_SEARCH_EVERY = 5  # frames, while nothing is in view
    MARGIN = RING_SEARCH[1] + 0.1  # look far enough beyond the face to see the ring outline

    def __init__(self) -> None:
        self._previous: list[Bushing] = []
        self._frames = 0

    def detect(self, frame: np.ndarray) -> list[Bushing]:
        self._frames += 1
        bushings = None
        if not self._previous:
            if self._frames % self.IDLE_SEARCH_EVERY != 0:
                return []
        elif self._frames % self.FULL_SEARCH_EVERY != 0:
            bushings = self._track(frame)
        if bushings is None:
            bushings = detect_bushings(frame)
        self._previous = bushings
        return bushings

    def _track(self, frame: np.ndarray) -> list[Bushing] | None:
        """Each bushing of the previous frame where it was, or None if one is gone."""
        _, blurred = _prepare(frame)
        bushings = []
        for old in self._previous:
            bushing = _fit_bushing(blurred, old.face.cx, old.face.cy, old.face.r * self.MARGIN)
            if bushing is None:
                return None
            bushings.append(bushing)
        bushings.sort(key=lambda b: (b.face.cx, b.face.cy))
        return bushings


def _put_text(frame: np.ndarray, text: str, origin: tuple[int, int], color) -> None:
    cv2.putText(frame, text, origin, cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 0, 0), 4, cv2.LINE_AA)
    cv2.putText(frame, text, origin, cv2.FONT_HERSHEY_SIMPLEX, 0.7, color, 2, cv2.LINE_AA)


def draw_bushings(frame: np.ndarray, bushings: list[Bushing]) -> np.ndarray:
    """Draw the circles and their sizes onto the frame (in place)."""
    for number, bushing in enumerate(bushings, start=1):
        for circle in bushing.circles:
            center = (int(round(circle.cx)), int(round(circle.cy)))
            # The ROI stands out; the supporting circles are thinner.
            thickness = 3 if circle.name == "face" else 1
            cv2.circle(
                frame, center, int(round(circle.r)), COLORS[circle.name], thickness, cv2.LINE_AA
            )
        face, ring = bushing.face, bushing.ring
        center = (int(round(face.cx)), int(round(face.cy)))
        cv2.drawMarker(frame, center, COLORS["face"], cv2.MARKER_CROSS, 20, 2, cv2.LINE_AA)
        # Number sits just outside the face circle, on its upper left.
        tag = (max(int(face.cx - face.r) - 10, 5), max(int(face.cy - face.r), 25))
        _put_text(frame, f"#{number}", tag, COLORS["face"])

        # One table row per bushing in the top left corner, so rows never overlap.
        # Each part has the colour of the circle it describes.
        face_text = (
            f"#{number}  ROI center ({face.cx:.0f}, {face.cy:.0f}) px  d {2 * face.r:.1f} px"
            f" = {FACE_DIAMETER_MM:g} mm  {bushing.mm_per_px * 1000:.1f} um/px   "
        )
        ring_text = (
            f"ring d {2 * ring.r:.1f} px = {RING_DIAMETER_MM:g} mm"
            f"  {bushing.ring_mm_per_px * 1000:.1f} um/px"
        )
        (face_width, _), _ = cv2.getTextSize(face_text, cv2.FONT_HERSHEY_SIMPLEX, 0.7, 2)
        _put_text(frame, face_text, (15, 28 * number), COLORS["face"])
        _put_text(frame, ring_text, (15 + face_width, 28 * number), COLORS["ring"])
    return frame
