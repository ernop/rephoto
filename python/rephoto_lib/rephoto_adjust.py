"""
A Rephoto retake drawn into its old photo's frame so the two line up. Two classes, each named on the page with how it
was made, beside the retake as taken:

- Reshaped: one change of the whole retake, and both photos cut to the largest box the retake fills. Every pixel in
  the box is the retake's own, moved only by that change; nothing is filled. The change is the simplest that lines it
  up, tried in this order:
  - turn: the camera turned on the spot, tilted, rolled and zoomed, four numbers: the homography
    K_old R K_retake^-1, each K from its photo's field of view. It never shears the retake or slants it more than a
    turn does. By the edges it turns at most 30 degrees either way, as on the phone; by the dense matches as far as
    the two frames overlap.
  - lens: the turn, and the retake's lens bending straight lines otherwise than the old photo's did (barrel or
    pincushion), one number more. This one is kept only when the dense matches show the turn alone leaves them apart
    and the curve brings them together.
  - plane: one flat surface filling much of the frame, seen from a little higher, lower or aside, eight numbers.
  When none fits, the one that fits most is kept, a plane only while it keeps near the turn, and the page says how
  much of the matched pixels it lines up.
- Redrawn, only when no change of the whole retake fits: each pixel moved to where RoMa v2 matched it, for a retake
  taken from elsewhere, where near and far things shift against each other (parallax). Where its matches do not hold
  (sky, bare walls, water, what changed), each pixel is drawn from where the retake's camera sees the old photo's
  point as MapAnything placed it, that camera fitted to the matches (filled()); or by the turn, when the points explain
  fewer of the matches than the turn does. Where the retake sees something nearer than the old photo does (a person or
  a cat moved, a parked car, a pole), what the retake shows there is drawn by the surfaces behind it, each as one
  plane, not by each of the old photo's points behind it, which stretched what stood in front into swirls; a change
  such as a person there in one photo and not the other is what a rephoto shows, never a black hole. Its box is the
  largest in which at most FILL_SHARE has no pixels of the retake's own and all of that is another retake's of the same
  visit, which fills it in the retake's light (finished()). The record says how much of the box each of these drew.

Two stages: first() computes Reshaped by the turn found by edges and SIFT matches, or by the plane when ECC's bend of
it lines up a quarter more. Then MapAnything places both cameras and each pixel's point (rephoto_standpoints), and
densely(): RoMa v2's dense matches judge each change in order, and the first that puts FIT_SHARE of the matched pixels
within FIT_TOLERANCE of where the matcher saw them is kept; when none does, Redrawn too. The matched pixels are those
the matcher sees in both photos whose match leads back to where it started (matched from the retake to the old photo,
it lands within CYCLE of the pixel): a pixel hidden in the retake, or matched wrongly, does not.

What both show is the part of the old frame a class's retake covers, changed or not, which is what a rephoto compares.
The old photo shows its own pixels throughout each box.

Points in common counts the SIFT matches a homography explains, as the phone app does.
"""
import io
import math
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageOps
from scipy.optimize import least_squares

from .rephoto_standpoints import DEPTH_TOLERANCE, Distances, model_pixels, photo_pixels

FULL_FRAME_DIAGONAL_MM = math.hypot(36.0, 24.0)


def angle_across(focal_35mm: float, width: int, height: int) -> float:
    """The horizontal angle of view in degrees of a picture width x height at this 35 mm equivalent focal length."""
    aspect = width / height
    frame_width_mm = FULL_FRAME_DIAGONAL_MM * aspect / math.hypot(aspect, 1)
    return math.degrees(2 * math.atan(frame_width_mm / (2 * focal_35mm)))


TURN, LENS, PLANE, DENSE = 'turn', 'lens', 'plane', 'dense'
# What the dense match draws from where its matches do not hold: MapAnything's points, or the turn (filled()).
POINTS = 'points'
# What judged the adjustment: the edges alone (first()), or RoMa v2's dense matches (densely()).
EDGES, DENSE_MATCHES = 'edges', 'dense matches'
# densely()'s rules; a pair adjusted by another version is due on the GPU again (3: filled by MapAnything's points;
# 4: what stands in front drawn by the drawing around it, not left out; 5: by the surfaces behind it, each one plane;
# 6: cut to the box with at most 3% filled, and that filled, its change kept; 7: Reshaped and Redrawn, Redrawn filled
# from other retakes only; 8: the turn as far as the two frames overlap;
# 9: guarded lens fit and exact radial inverse, wider dense turn/tilt/roll/zoom bounds, polished plane with optional
# lens curve and projective health check, exact largest-rectangle crop, and cubic resampling;
# 10: filled() requires MapAnything points to explain at least MIN_POINTS_FIT and beat the global base by FIT_GAIN
# (dropping the 5x5 dilated fold mask that smeared real depth edges), layered() guards against local horizon crossing,
# coverage() accounts for lens curve, first() checks ECC plane health, and densely() clears removed forms).
VERSION = 10
RESHAPED, REDRAWN = 'reshaped', 'redrawn'
# What drew each cell of Redrawn's grid: its matches, its base (MapAnything's points, or the turn), or the surfaces
# behind what stands in front.
BY_MATCHES, BY_BASE, BY_PLANES = 0, 1, 2


@dataclass(frozen=True)
class Files:
    """A class's files in the pair's folder: the retake drawn and the old photo, both cut to its box (finished()); for
    Redrawn, where in the box the retake has pixels of its own (white); and the change that draws the retake, to draw
    it again when another retake of its visit fills Redrawn."""
    picture: str
    old: str
    own: str
    change: str

    @property
    def all(self) -> tuple[str, str, str, str]:
        return self.picture, self.old, self.own, self.change


FILES = {kind: Files(f'{kind}.jpg', f'{kind}-old.jpg', f'{kind}.png', f'{kind}.npz') for kind in (RESHAPED, REDRAWN)}
# The box: of BOX_SHAPES shapes from BOX_ASPECTS[0] to BOX_ASPECTS[1] (width over height), the
# largest in which at most FILL_SHARE has no pixels of the retake's own, all of that filled from other retakes; found
# on blocks BOX_BLOCK pixels square.
FILL_SHARE = 0.03
BOX_SHAPES = 41
BOX_ASPECTS = (0.5, 2.0)
BOX_BLOCK = 8
# A fill is put in the retake's light: the ratio of its light to the other photo's where both have pixels, on pictures
# LIGHT_SCALE times smaller, smoothed over LIGHT_BLUR of their diagonal; trusted where LIGHT_HELD of the smoothing's
# weight has pixels of both, and carried from there into the rest. LIGHT_FLOOR keeps black from ruling the ratio.
LIGHT_SCALE = 8
LIGHT_BLUR = 0.03
LIGHT_HELD = 0.2
LIGHT_FLOOR = 0.005

MATCH_SIDE = 1600
FEATURES = 4000
RATIO = 0.75
THRESHOLD_PX = 3.0
MIN_MATCHES = 12
# A photo without a field of view is taken to see what a 26 mm lens sees on a 35 mm camera, as phones' main cameras do.
DEFAULT_FOCAL_35MM = 26
# The search: the retake's zoom from 0.6 to 1.6 times what the two fields of view say, a step 4%; its roll up to 6
# degrees either way, a step 2; turn and tilt by FFT, within half the frame. Its pictures are this long, pixels.
ZOOMS = (0.6, 1.6)
ZOOM_STEP = 1.04
ROLLS = 6.0
ROLL_STEP = 2.0
SEARCH_SIDE = 256
SEARCH_BLUR = 2.0
# How many of the search's surest finds are refined: by the correlation peak's height over the rest of the search
# area, in standard deviations (the live match's confidence).
STARTS = 3
GUARD = 3
# The search also starts from the turns that put the most of SIFT's matches within each of MATCHED_TOLERANCES of the old
# frame's diagonal, matched on pictures MATCHED_SIDE long with up to MATCHED_FEATURES points each, when at least
# MATCHED_AGREE of them are. Edges that run mostly level (a horizon, a shore, strata) line up along
# themselves at any turn, so the correlation peaks where the pictures overlap most, at no turn, and the right turn can
# be none of its surest. Wrong matches agree with some turn too, mostly 2 to 5 of them on his pairs (a night photo
# against a day one, a marina's many masts), and the edges can prefer that turn.
MATCHED_SIDE = 2400
MATCHED_FEATURES = 12000
MATCHED_TOLERANCES = (0.005, 0.01, 0.02)
MATCHED_AGREE = 8
# The refinement's first steps: turn, tilt and roll in degrees, and the zoom's logarithm. They halve when no step does
# better: on pictures ROUGH_SIDE long for each start until ROUGH_FINEST times smaller, then for the best on pictures
# WORK_SIDE long until FINEST times smaller. The numbers stay within LIMITS, as on the phone (Turn.kt); the dense
# matches' turn within overlapping()'s.
STEPS = (0.5, 0.5, 0.75, 0.015)
ROUGH_SIDE = 400
ROUGH_FINEST = 8
WORK_SIDE = 800
FINEST = 32
LIMITS = ((-30.0, 30.0), (-30.0, 30.0), (-10.0, 10.0), (math.log(0.5), math.log(2.0)))
SCORE_BLURS = (1.0, 2.0, 4.0)
# The bend: ECC coarse to fine; kept when it lines up BEND_GAIN more than the turn and puts no point of the retake
# (on a 3 x 3 grid from 10% to 90% of it) farther from where the turn put it than BEND_MOVE of the old frame's
# diagonal. Bends that strayed farther lined up nothing that mattered, or folded the retake.
ECC_BLURS = (4.0, 2.0, 1.0)
BEND_GAIN = 0.25
BEND_MOVE = 0.1
# An adjustment by the edges alone must cover this much of the old frame.
MIN_COVERAGE = 0.35
# The dense matches: a pixel both photos show is one the matcher is at least SURE of seeing in both, whose match leads
# back from the retake to within CYCLE of it, as a share of the old frame's diagonal (0.25% is 4 pixels across a 1,600
# pixel wide window). RoMa v2's sureness runs low: its own benchmark settings count all above 0.05 as sure. Specks of
# the region smaller than PIECE of the frame go, and holes in it that small are filled.
SURE = 0.05
CYCLE = 0.0025
PIECE = 0.002
# A change fits when it puts FIT_SHARE of the pixels both show within FIT_TOLERANCE of where the matcher saw them, as a
# share of the old frame's diagonal (0.25% is 4 pixels across a 1,600 pixel wide window). Fitted on up to FIT_POINTS of
# them, as every fit to the dense matches is: OpenCV's USAC fails past about 46,000 points (std::bad_alloc, and the
# process can crash after it), and a real pair has hundreds of thousands. Judged on every one, on a grid at most
# FIT_GRID cells along a side. Each change is the one that puts the most of them within the tolerance, as RANSAC finds
# them: the plane by OpenCV's USAC_ACCURATE (on his 25 pairs with enough matches it put as many within as MAGSAC or
# more, up to 12 points more of 100), the turn from the turns through TURN_TRIES random pairs of them; then the turn and
# the lens curve refined with a bounded loss, which a part that does not fit cannot pull off the part that does (soft
# L1 settled between near and far, fitting neither).
FIT_SHARE = 0.85
FIT_GAIN = 0.03
FIT_TOLERANCE = 0.0025
FIT_POINTS = 10_000
REFINE_POINTS = 2_000
FIT_GRID = 640
TURN_TRIES = 500
# The lens curve's strength k1 stays within this, either way: barrel below 0, pincushion above.
LENS_LIMIT = 0.3
# A plane keeps a lens curve on top of it only when that brings at least this share more matches within tolerance.
PLANE_LENS_GAIN = 0.01
# A plane homography is geometrically healthy when every visible cell and retake corner stays in front of the camera
# (positive projective depth and Jacobian determinant), local stretch ratio stays at most MAX_PLANE_ANISO and the
# scale varies by at most MAX_PLANE_SCALE_RATIO across the overlap.
MAX_PLANE_ANISO = 2.5
MAX_PLANE_SCALE_RATIO = 4.0
# Dense matches measure wider roll and zoom than edge-only search safely permits.
DENSE_ROLL_LIMIT = 35.0
DENSE_ZOOM_LIMITS = (math.log(0.25), math.log(4.0))
# Under this share of the old frame whose matches hold, the dense matches say too little to judge by: the edges'
# adjustment stays.
MIN_MATCHED = 0.05
# completed()'s pyramid ends at a level this many cells along its shorter side, where the carried difference fades by
# FADE against the share of cells nearby whose matches hold.
FILL_COARSEST = 8
FADE = 0.05
# filled(): MapAnything's points draw where the matches do not hold when, seen by the retake's camera fitted to the
# matches (RANSAC over PNP_TRIES, then refined on those within BASE_TOLERANCE of the retake's diagonal), they put at
# least MIN_POINTS_FIT of the matches within BASE_TOLERANCE and at least FIT_GAIN more than the global base does.
# Points less than NEAREST metres ahead of the retake's camera are not seen by it.
BASE_TOLERANCE = 0.01
MIN_POINTS_FIT = 0.5
PNP_TRIES = 1000
NEAREST = 0.1
# Where the retake sees something nearer, the old photo's points behind it are drawn as up to LAYERS flat surfaces,
# each fitted while LAYER_SHARE of those points is left that the ones before do not put within BASE_TOLERANCE.
LAYERS = 4
LAYER_SHARE = 0.1
# Each surface is fitted to at most FIT_POINTS of them, evenly spread.
# The old photo's sky is what has no distance across SKY_WIDTH of MapAnything's pixels, not the thinner edges between
# near and far it leaves out. A region where the retake sees something nearer is drawn by the surfaces behind it from
# HIDDEN_PIECE of the frame up; a smaller one is taken for noise in the distances (on water, the reflections MapAnything
# puts far below).
SKY_WIDTH = 7
HIDDEN_PIECE = 0.005
# The adjusted photos are a second JPEG generation of each: at 92 a drawn scene comes back 0.17 levels of 255 further
# off than at 95, in three quarters of the bytes (experiments/rephoto-adjust/crop_quality.py).
JPEG_QUALITY = 92


@dataclass
class Camera:
    """A photo's camera as a pinhole: its upright picture's size, and its focal length in pixels."""
    width: int
    height: int
    focal: float

    def matrix(self, zoom: float = 1.0) -> np.ndarray:
        return np.array([[self.focal * zoom, 0, self.width / 2], [0, self.focal * zoom, self.height / 2], [0, 0, 1.0]])


def camera(picture: np.ndarray, fov: float | None) -> Camera:
    """The camera of an upright picture that saw fov degrees across it, or what a phone's main camera sees."""
    height, width = picture.shape[:2]
    if fov is None:
        fov = angle_across(DEFAULT_FOCAL_35MM, width, height)
    return Camera(width, height, width / 2 / math.tan(math.radians(fov) / 2))


def cameras(old: np.ndarray, new: np.ndarray, old_fov: float | None, new_fov: float | None) -> tuple[Camera, Camera]:
    """Both cameras; a photo without a field of view is taken to see what the other does, as a retake framed as its
    old photo was would."""
    return (camera(old, old_fov if old_fov is not None else new_fov),
            camera(new, new_fov if new_fov is not None else old_fov))


def turned(old: Camera, new: Camera, turn: float, tilt: float, roll: float, zoom: float) -> np.ndarray:
    """The homography from the retake's pixels to the old photo's, for a retake that looked turn degrees right of the
    old photo and tilt up, whose picture turns roll degrees clockwise to line up, through a lens zoom times as long as
    its field of view says."""
    t, p, r = np.radians([turn, tilt, roll])
    right = np.array([[math.cos(t), 0, math.sin(t)], [0, 1, 0], [-math.sin(t), 0, math.cos(t)]])
    up = np.array([[1, 0, 0], [0, math.cos(p), -math.sin(p)], [0, math.sin(p), math.cos(p)]])
    clockwise = np.array([[math.cos(r), -math.sin(r), 0], [math.sin(r), math.cos(r), 0], [0, 0, 1]])
    homography = old.matrix() @ right @ up @ clockwise @ np.linalg.inv(new.matrix(zoom))
    return homography / homography[2, 2]


def scale_of(old: Camera, new: Camera, zoom: float) -> float:
    """How many times as large things look in the retake as in the old photo, each against its width."""
    return (new.focal * zoom / new.width) / (old.focal / old.width)


def upright(path: Path) -> np.ndarray:
    """The photo as displayed (EXIF orientation applied), BGR."""
    with Image.open(path) as image:
        rgb = np.asarray(ImageOps.exif_transpose(image).convert('RGB'))
    return cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)


def resized(image: np.ndarray, width: int) -> tuple[np.ndarray, float]:
    scale = width / image.shape[1]
    size = (width, max(1, round(image.shape[0] * scale)))
    return cv2.resize(image, size, interpolation=cv2.INTER_AREA), scale


def gray(image: np.ndarray) -> np.ndarray:
    return cv2.createCLAHE(2.0, (8, 8)).apply(cv2.cvtColor(image, cv2.COLOR_BGR2GRAY))


def scaling(scale_x: float, scale_y: float | None = None) -> np.ndarray:
    return np.diag([scale_x, scale_x if scale_y is None else scale_y, 1.0])


def match(old_gray: np.ndarray, new_gray: np.ndarray, features: int = FEATURES) -> tuple[np.ndarray, np.ndarray]:
    """Matched points (old, new), each N x 2: ratio test, and each point the other's nearest."""
    sift = cv2.SIFT_create(features)
    old_keys, old_descriptors = sift.detectAndCompute(old_gray, None)
    new_keys, new_descriptors = sift.detectAndCompute(new_gray, None)
    if old_descriptors is None or new_descriptors is None or len(old_descriptors) < 2 or len(new_descriptors) < 2:
        return np.zeros((0, 2), np.float32), np.zeros((0, 2), np.float32)
    matcher = cv2.BFMatcher(cv2.NORM_L2)
    nearest_new = {m.queryIdx: m.trainIdx for m in matcher.match(old_descriptors, new_descriptors)}
    old, new = [], []
    for pair in matcher.knnMatch(new_descriptors, old_descriptors, k=2):
        if len(pair) == 2 and pair[0].distance < RATIO * pair[1].distance \
                and nearest_new.get(pair[0].trainIdx) == pair[0].queryIdx:
            new.append(new_keys[pair[0].queryIdx].pt)
            old.append(old_keys[pair[0].trainIdx].pt)
    return np.float32(old).reshape(-1, 2), np.float32(new).reshape(-1, 2)


def points_in_common(old: np.ndarray, new: np.ndarray) -> tuple[int, int]:
    """SIFT's mutual matches at MATCH_SIDE, and how many of them the homography MAGSAC fits explains, as the app counts
    them."""
    small_old, _ = resized(old, round(MATCH_SIDE * old.shape[1] / max(old.shape[:2])))
    small_new, _ = resized(new, round(MATCH_SIDE * new.shape[1] / max(new.shape[:2])))
    old_points, new_points = match(gray(small_old), gray(small_new))
    if len(old_points) < MIN_MATCHES:
        return len(old_points), 0
    found, inliers = cv2.findHomography(new_points, old_points, cv2.USAC_MAGSAC, THRESHOLD_PX,
                                        maxIters=10_000, confidence=0.999)
    return len(old_points), 0 if found is None else int(np.count_nonzero(inliers))


def coverage(change: 'Change | np.ndarray', old_size: tuple[int, int], new_size: tuple[int, int]) -> float:
    """The share of the old frame the warped retake covers, on a 32 x 24 grid as the app counts it."""
    (old_width, old_height), (new_width, new_height) = old_size, new_size
    xs, ys = np.meshgrid((np.arange(32) + 0.5) * old_width / 32, (np.arange(24) + 0.5) * old_height / 24)
    if isinstance(change, Change):
        bx, by = change.to_retake(xs, ys, old_size)
        inside = (bx >= 0) & (bx < new_width) & (by >= 0) & (by < new_height)
        return float(inside.mean())
    points = np.stack([xs.ravel(), ys.ravel()], axis=1).reshape(-1, 1, 2)
    back = cv2.perspectiveTransform(points, np.linalg.inv(change)).reshape(-1, 2)
    inside = (back[:, 0] >= 0) & (back[:, 0] < new_width) & (back[:, 1] >= 0) & (back[:, 1] < new_height)
    return float(inside.mean())


def field(image: np.ndarray, blur: float) -> np.ndarray:
    """Edge directions, doubled so a light-to-dark edge counts as its reverse, weighted by strength against the
    picture's typical edge (LiveMatch.kt)."""
    smooth = cv2.GaussianBlur(image, (0, 0), blur)
    gx = cv2.Sobel(smooth, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(smooth, cv2.CV_32F, 0, 1, ksize=3)
    strength = gx * gx + gy * gy
    return ((gx * gx - gy * gy) + 2j * gx * gy) / (strength + 0.25 * strength.mean() + 1e-9)


def agreement(old_fields: list[np.ndarray], new: np.ndarray, valid: np.ndarray) -> float:
    """The two pictures' edge fields' normalized correlation where both have pixels, averaged over SCORE_BLURS."""
    scores = []
    for old_field, blur in zip(old_fields, SCORE_BLURS):
        a, b = old_field * valid, field(new, blur) * valid
        energy = math.sqrt(float(np.sum(np.abs(a) ** 2)) * float(np.sum(np.abs(b) ** 2)))
        scores.append(float(np.real(np.vdot(b, a))) / energy if energy > 0 else 0.0)
    return float(np.mean(scores))


def edges(image: np.ndarray) -> np.ndarray:
    """Edge strength for ECC, log-compressed so strong and faint edges both count."""
    smooth = cv2.GaussianBlur(image, (0, 0), 1.5)
    return np.log1p(cv2.magnitude(cv2.Sobel(smooth, cv2.CV_32F, 1, 0), cv2.Sobel(smooth, cv2.CV_32F, 0, 1)))


def moved(one: np.ndarray, other: np.ndarray, new_size: tuple[int, int]) -> float:
    """How far apart the two homographies put the retake's points, at most, on a 3 x 3 grid from 10% to 90% of it."""
    width, height = new_size
    points = np.float64([[x * width, y * height] for x in (0.1, 0.5, 0.9) for y in (0.1, 0.5, 0.9)]).reshape(-1, 1, 2)
    apart = cv2.perspectiveTransform(points, one) - cv2.perspectiveTransform(points, other)
    return float(np.max(np.hypot(apart[..., 0], apart[..., 1])))


def homography_healthy(homography: np.ndarray, old_size: tuple[int, int], new_size: tuple[int, int]) -> bool:
    """Whether a retake-to-old homography maps the overlap without folding, crossing the line at infinity, or extreme
    projective stretching (anisotropy <= MAX_PLANE_ANISO, scale variation <= MAX_PLANE_SCALE_RATIO)."""
    old_w, old_h = old_size
    new_w, new_h = new_size
    if not np.isfinite(homography).all():
        return False
    corners = np.array([[0.0, 0.0, 1.0], [new_w, 0.0, 1.0], [new_w, new_h, 1.0], [0.0, new_h, 1.0]])
    if np.any(corners @ homography[2] <= 1e-9):
        return False
    try:
        inv = np.linalg.inv(homography)
    except np.linalg.LinAlgError:
        return False
    if not np.isfinite(inv).all() or abs(inv[2, 2]) < 1e-12:
        return False
    inv = inv / inv[2, 2]
    xs, ys = np.meshgrid(np.linspace(0.0, old_w - 1.0, 9), np.linspace(0.0, old_h - 1.0, 9))
    w = inv[2, 0] * xs + inv[2, 1] * ys + inv[2, 2]
    ahead = w > 1e-9
    safe_w = np.where(ahead, w, 1.0)
    bx = (inv[0, 0] * xs + inv[0, 1] * ys + inv[0, 2]) / safe_w
    by = (inv[1, 0] * xs + inv[1, 1] * ys + inv[1, 2]) / safe_w
    vis = ahead & (bx >= 0) & (bx <= new_w - 1) & (by >= 0) & (by <= new_h - 1)
    if int(vis.sum()) < 4:
        return False
    j00 = (inv[0, 0] - bx * inv[2, 0]) / safe_w
    j01 = (inv[0, 1] - bx * inv[2, 1]) / safe_w
    j10 = (inv[1, 0] - by * inv[2, 0]) / safe_w
    j11 = (inv[1, 1] - by * inv[2, 1]) / safe_w
    det = j00 * j11 - j01 * j10
    if np.any(det[vis] <= 1e-9):
        return False
    tr = j00 ** 2 + j01 ** 2 + j10 ** 2 + j11 ** 2
    disc = np.sqrt(np.maximum(0.0, tr ** 2 - 4.0 * det ** 2))
    smax = np.sqrt(np.maximum(0.0, 0.5 * (tr + disc)))
    smin = np.sqrt(np.maximum(1e-12, 0.5 * (tr - disc)))
    aniso = float(np.max(smax[vis] / np.maximum(smin[vis], 1e-6)))
    scale_ratio = float(np.max(smax[vis]) / max(float(np.min(smin[vis])), 1e-6))
    return aniso <= MAX_PLANE_ANISO and scale_ratio <= MAX_PLANE_SCALE_RATIO


@dataclass
class Dense:
    """RoMa v2's evidence for a pair. For each cell of a grid over the old photo's upright
    frame, the retake's pixel the matcher put its centre at, and how sure it is that both photos show it; and for each
    cell of a grid over the retake's, the old photo's pixel. All pixels are the upright photos' at full size."""
    warp: np.ndarray  # rows x columns x 2, float32: the retake's (x, y) for each cell's centre
    sure: np.ndarray  # rows x columns, float32, 0 to 1
    back: np.ndarray  # rows x columns x 2 over the retake, float32: the old photo's (x, y) for each cell's centre


def cell_centres(rows: int, columns: int, old_size: tuple[int, int]) -> tuple[np.ndarray, np.ndarray]:
    """The old photo's pixel at the centre of each cell of a grid of rows x columns over it."""
    width, height = old_size
    xs = ((np.arange(columns) + 0.5) * width / columns - 0.5).astype(np.float32)
    ys = ((np.arange(rows) + 0.5) * height / rows - 0.5).astype(np.float32)
    return np.meshgrid(xs, ys)


def on_grid(grid: np.ndarray, xs: np.ndarray, ys: np.ndarray, size: tuple[int, int]) -> np.ndarray:
    """A grid's values (one channel) over a photo of size at its pixels xs, ys, bilinearly between its cells'
    centres."""
    rows, columns = grid.shape[:2]
    width, height = size
    gx = ((xs + 0.5) * columns / width - 0.5).astype(np.float32)
    gy = ((ys + 0.5) * rows / height - 0.5).astype(np.float32)
    return cv2.remap(grid.astype(np.float32), gx, gy, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)


@dataclass
class Change:
    """A change of the retake that draws it into the old photo's frame."""
    method: str
    homography: np.ndarray | None = None  # turn, lens and plane: the retake's pixels to the old photo's
    lens: float = 0.0  # lens: k1 of the retake against the old photo, about its centre, r 1 at its corners
    numbers: tuple[float, float, float, float] | None = None  # turn and lens: (turn, tilt, roll, zoom)
    warp: np.ndarray | None = None  # dense: completed(), on Dense.warp's grid
    sources: np.ndarray | None = None  # dense: what drew each cell of that grid, BY_MATCHES, BY_BASE or BY_PLANES
    new_size: tuple[int, int] = (0, 0)

    def curved(self, xs: np.ndarray, ys: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        """The retake's pixels with its lens curve against the old photo's taken out."""
        if not self.lens:
            return xs, ys
        width, height = self.new_size
        cx, cy, reach = width / 2, height / 2, math.hypot(width, height) / 2
        factor = 1 + self.lens * (((xs - cx) ** 2 + (ys - cy) ** 2) / reach ** 2)
        return cx + (xs - cx) * factor, cy + (ys - cy) * factor

    def to_old(self, xs: np.ndarray, ys: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        """Where a turn, a lens curve or a plane puts the retake's pixels xs, ys in the old photo."""
        xs, ys = self.curved(xs, ys)
        h = self.homography
        w = h[2, 0] * xs + h[2, 1] * ys + h[2, 2]
        return (h[0, 0] * xs + h[0, 1] * ys + h[0, 2]) / w, (h[1, 0] * xs + h[1, 1] * ys + h[1, 2]) / w

    def to_retake(self, xs: np.ndarray, ys: np.ndarray, old_size: tuple[int, int]) -> tuple[np.ndarray, np.ndarray]:
        """The retake's pixel drawn at each of the old photo's pixels xs, ys."""
        if self.method == DENSE:
            return on_grid(self.warp[..., 0], xs, ys, old_size), on_grid(self.warp[..., 1], xs, ys, old_size)
        h = np.linalg.inv(self.homography)
        h = h / h[2, 2]
        w = h[2, 0] * xs + h[2, 1] * ys + h[2, 2]
        # A pixel whose ray points behind the retake's camera (w at or below 0) is nowhere in it.
        ahead = w > 1e-9
        w = np.where(ahead, w, 1.0)
        straight_x = np.where(ahead, (h[0, 0] * xs + h[0, 1] * ys + h[0, 2]) / w, -1.0)
        straight_y = np.where(ahead, (h[1, 0] * xs + h[1, 1] * ys + h[1, 2]) / w, -1.0)
        if not self.lens:
            return straight_x, straight_y
        width, height = self.new_size
        cx, cy, reach = width / 2, height / 2, math.hypot(width, height) / 2
        dx, dy = straight_x - cx, straight_y - cy
        r_d = np.hypot(dx, dy) / reach
        k1 = self.lens
        if k1 < 0:
            r_peak = 1.0 / math.sqrt(-3.0 * k1)
            r_cap = r_peak - 1e-6
            in_domain = ahead & (r_d < r_peak * (2.0 / 3.0))
        else:
            r_cap = 10.0
            in_domain = ahead
        r = np.where(in_domain, np.minimum(r_d, r_cap * 0.9), 0.0)
        for _ in range(8):  # Newton's method on r * (1 + k1 * r^2) = r_d settles to < 1e-12 inside the domain
            f = r * (1.0 + k1 * r * r) - r_d
            df = 1.0 + 3.0 * k1 * r * r
            r = np.clip(r - f / np.maximum(df, 1e-6), 0.0, r_cap)
        ratio = np.where(r_d > 1e-12, r / np.maximum(r_d, 1e-12), 1.0)
        bx = np.where(in_domain, cx + dx * ratio, -1.0)
        by = np.where(in_domain, cy + dy * ratio, -1.0)
        return bx, by

    def covers(self, xs: np.ndarray, ys: np.ndarray, old_size: tuple[int, int]) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        """The retake's pixels at the old photo's xs, ys, and whether both photos show each: the retake has it."""
        bx, by = self.to_retake(xs, ys, old_size)
        return bx.astype(np.float32), by.astype(np.float32), in_frame(bx, by, self.new_size)


def in_frame(xs: np.ndarray, ys: np.ndarray, size: tuple[int, int]) -> np.ndarray:
    """Whether each pixel xs, ys is inside a photo of size."""
    width, height = size
    return (xs >= 0) & (xs <= width - 1) & (ys >= 0) & (ys <= height - 1)


@dataclass
class Drawn:
    """A change drawn into the old photo's whole frame: the retake adjusted, black where it has no pixels, and where it
    has them, which both photos show."""
    adjusted: np.ndarray
    shared: np.ndarray  # bool

    @property
    def share(self) -> float:
        """Of the old frame, what both show."""
        return float(self.shared.mean())


def drawn(old: np.ndarray, new: np.ndarray, change: Change, coarse: int = 4) -> Drawn | None:
    """The change drawn at full size into the old photo's frame; None when the photos show nothing in common. Where both
    show is found on every coarse-th pixel first, for the box round it, then on every pixel inside that."""
    height, width = old.shape[:2]
    xs, ys = np.meshgrid(np.arange(0, width, coarse, dtype=np.float32), np.arange(0, height, coarse, dtype=np.float32))
    _, _, inside = change.covers(xs, ys, (width, height))
    if not inside.any():
        return None
    rows, columns = np.nonzero(inside)
    left, right = max(0, (columns.min() - 1) * coarse), min(width, (columns.max() + 2) * coarse)
    top, bottom = max(0, (rows.min() - 1) * coarse), min(height, (rows.max() + 2) * coarse)
    xs, ys = np.meshgrid(np.arange(left, right, dtype=np.float32), np.arange(top, bottom, dtype=np.float32))
    bx, by, inside = change.covers(xs, ys, (width, height))
    del xs, ys
    if not inside.any():
        return None
    part = cv2.remap(new, bx, by, cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT)
    part[~inside] = 0
    adjusted, shared = np.zeros_like(old), np.zeros((height, width), bool)
    adjusted[top:bottom, left:right], shared[top:bottom, left:right] = part, inside
    return Drawn(adjusted, shared)


def _largest_rect_in_mask(mask: np.ndarray, min_aspect: float, max_aspect: float) -> tuple[int, int, int, int]:
    """Exact largest all-True axis-aligned rectangle (x, y, width, height) in a 2D boolean mask with width/height
    inside [min_aspect, max_aspect], via a monotone histogram stack in O(rows * columns)."""
    rows, columns = mask.shape
    heights = np.zeros(columns, dtype=np.int32)
    best_area = 0
    best = (0, 0, 0, 0)
    for y in range(rows):
        heights = np.where(mask[y], heights + 1, 0)
        stack: list[tuple[int, int]] = []
        for x in range(columns + 1):
            cur = int(heights[x]) if x < columns else 0
            start = x
            while stack and stack[-1][1] > cur:
                sx, sh = stack.pop()
                sw = x - sx
                wide = min(sw, int(sh * max_aspect + 1e-9))
                if wide > 0 and wide >= sh * min_aspect - 1e-9:
                    area = wide * sh
                    if area > best_area:
                        best_area = area
                        best = (sx + (sw - wide) // 2, y - sh + 1, wide, sh)
                start = sx
            if cur > 0 and (not stack or stack[-1][1] < cur):
                stack.append((start, cur))
    return best


def boxed(own: np.ndarray, fill: np.ndarray | None = None) -> tuple[int, int, int, int]:
    """The box a class shows, [x, y, width, height] in the frame's pixels: the largest the retake's own pixels fill
    (Reshaped, exact largest rectangle on BOX_BLOCK blocks expanded to single pixels), or with fill, where other
    retakes have pixels (Redrawn), of BOX_SHAPES shapes and the frame's own, the largest in which at most FILL_SHARE
    has none of the retake's own and fill has all of those. (0, 0, 0, 0) when no BOX_BLOCK block
    is the retake's."""
    height, width = own.shape
    rows, columns = height // BOX_BLOCK, width // BOX_BLOCK
    if rows < 1 or columns < 1:
        return (0, 0, 0, 0)

    def held_blocks(mask: np.ndarray) -> np.ndarray:
        return mask[:rows * BOX_BLOCK, :columns * BOX_BLOCK].reshape(rows, BOX_BLOCK, columns, BOX_BLOCK).all(axis=(1, 3))

    if fill is None:
        blocks = held_blocks(own)
        if not blocks.any():
            return (0, 0, 0, 0)
        frame_aspect = width / max(height, 1)
        min_aspect = min(BOX_ASPECTS[0], frame_aspect)
        max_aspect = max(BOX_ASPECTS[1], frame_aspect)
        bx, by, bw, bh = _largest_rect_in_mask(blocks, min_aspect, max_aspect)
        if bw == 0 or bh == 0:
            return (0, 0, 0, 0)
        left, top = bx * BOX_BLOCK, by * BOX_BLOCK
        right, bottom = left + bw * BOX_BLOCK, top + bh * BOX_BLOCK
        # Expand each edge pixel-by-pixel while every pixel remains in own and aspect stays in bounds.
        while left > 0 and own[top:bottom, left - 1].all() and (right - (left - 1)) / (bottom - top) <= max_aspect + 1e-9:
            left -= 1
        while right < width and own[top:bottom, right].all() and ((right + 1) - left) / (bottom - top) <= max_aspect + 1e-9:
            right += 1
        while top > 0 and own[top - 1, left:right].all() and (right - left) / (bottom - (top - 1)) >= min_aspect - 1e-9:
            top -= 1
        while bottom < height and own[bottom, left:right].all() and (right - left) / ((bottom + 1) - top) >= min_aspect - 1e-9:
            bottom += 1
        return (left, top, right - left, bottom - top)

    def lacking(mask: np.ndarray) -> np.ndarray:
        """How many blocks mask does not hold, summed from the top left: an integral image, a zero row and column
        first."""
        return np.pad((~held_blocks(mask)).astype(np.int64).cumsum(0).cumsum(1), ((1, 0), (1, 0)))

    def summed(table: np.ndarray, tall: int, wide: int) -> np.ndarray:
        return table[tall:, wide:] - table[:-tall, wide:] - table[tall:, :-wide] + table[:-tall, :-wide]

    missing = lacking(own)
    unfilled = lacking(own | fill)
    allowed = FILL_SHARE

    def placed(tall: int, wide: int) -> tuple[int, int] | None:
        """Where a box of tall x wide blocks lacks the fewest of the retake's own with nothing left unfilled,
        (left, top), when that is few enough."""
        if wide < 1 or tall > rows or wide > columns:
            return None
        sums = np.where(summed(unfilled, tall, wide) == 0, summed(missing, tall, wide), wide * tall + 1)
        top, left = np.unravel_index(np.argmin(sums), sums.shape)
        return (int(left), int(top)) if sums[top, left] <= allowed * wide * tall else None

    best, found = 0, (0, 0, 0, 0)
    for aspect in [*np.geomspace(*BOX_ASPECTS, BOX_SHAPES), columns / max(rows, 1)]:
        low, high, spot = 0, rows, None
        while low < high:
            middle = (low + high + 1) // 2
            at = placed(middle, int(middle * aspect + 1e-9))
            if at is None:
                high = middle - 1
            else:
                low, spot = middle, at
        wide = int(low * aspect + 1e-9)
        if spot is not None and wide * low > best:
            best = wide * low
            found = (spot[0] * BOX_BLOCK, spot[1] * BOX_BLOCK, wide * BOX_BLOCK, low * BOX_BLOCK)
    return found


def linear(picture: np.ndarray) -> np.ndarray:
    """8-bit sRGB values as linear light, 0 to 1 (IEC 61966-2-1)."""
    v = picture.astype(np.float32) / 255
    return np.where(v <= 0.04045, v / 12.92, ((v + 0.055) / 1.055) ** 2.4)


def encoded(light: np.ndarray) -> np.ndarray:
    """Linear light as 8-bit sRGB values."""
    v = np.clip(light, 0, 1)
    v = np.where(v <= 0.0031308, v * 12.92, 1.055 * v ** (1 / 2.4) - 0.055)
    return np.clip(v * 255 + 0.5, 0, 255).astype(np.uint8)


def carried(values: np.ndarray, held: np.ndarray) -> np.ndarray:
    """values (rows x columns x channels) where held, and elsewhere carried in from the nearest held (push-pull:
    averaged down a pyramid, then filled back up it)."""
    levels = [(values * held[..., None], held)]
    while min(levels[-1][1].shape) > FILL_COARSEST:
        values, weights = levels[-1]
        levels.append((cv2.pyrDown(values), cv2.pyrDown(weights)))
    values, weights = levels[-1]
    estimate = values / np.maximum(weights, 1e-6)[..., None]
    for values, weights in reversed(levels[:-1]):
        coarse = cv2.pyrUp(estimate, dstsize=(weights.shape[1], weights.shape[0]))
        trust = np.clip(weights, 0, 1)[..., None]
        estimate = trust * values / np.maximum(weights, 1e-6)[..., None] + (1 - trust) * coarse
    return estimate


def lighting(target: np.ndarray, source: np.ndarray, both: np.ndarray) -> np.ndarray:
    """How much brighter the target is than the source, per channel, as the logarithm of the ratio of their linear
    light, on pictures LIGHT_SCALE times smaller than the frame: where both have pixels, smoothed over LIGHT_BLUR of the
    diagonal, and carried from there into the rest."""
    height, width = both.shape
    small = (max(1, width // LIGHT_SCALE), max(1, height // LIGHT_SCALE))
    held = (cv2.resize(both.astype(np.float32), small, interpolation=cv2.INTER_AREA) > 0.99).astype(np.float32)
    ratio = (np.log(linear(cv2.resize(target, small, interpolation=cv2.INTER_AREA)) + LIGHT_FLOOR)
             - np.log(linear(cv2.resize(source, small, interpolation=cv2.INTER_AREA)) + LIGHT_FLOOR))
    sigma = LIGHT_BLUR * math.hypot(*small)
    spread = cv2.GaussianBlur(ratio * held[..., None], (0, 0), sigma)
    weight = cv2.GaussianBlur(held, (0, 0), sigma)
    return carried(spread / np.maximum(weight, 1e-6)[..., None], (weight > LIGHT_HELD).astype(np.float32))


def in_light(source: np.ndarray, light: np.ndarray, box: tuple[int, int, int, int], where: np.ndarray) -> np.ndarray:
    """The source's pixels in the box where `where` holds (N x 3), put in the light lighting() found."""
    x, y, width, height = box
    frame = (source.shape[1], source.shape[0])
    ratio = cv2.resize(light, frame, interpolation=cv2.INTER_LINEAR)[y:y + height, x:x + width][where]
    return encoded(linear(source[y:y + height, x:x + width][where]) * np.exp(ratio))


@dataclass
class Finished:
    """A class as the page shows it: the box, [x, y, width, height] of the old frame, and in it the retake drawn, what
    it does not reach filled from other retakes, the old photo, and where the retake has pixels of its own."""
    box: tuple[int, int, int, int]
    adjusted: np.ndarray
    old: np.ndarray
    shared: np.ndarray  # bool

    @property
    def from_retakes(self) -> float:
        """Of the box, what other retakes fill."""
        return float((~self.shared).mean())


def finished(old: np.ndarray, own: Drawn, others: Sequence[Drawn] = ()) -> Finished | None:
    """Both pictures cut to the box (boxed()): with no others, the largest the retake fills (Reshaped); with others
    drawn into the same frame (Redrawn), the largest in which at most FILL_SHARE is not the retake's and all of that
    is theirs, filled from them in their order, each put in the retake's light (lighting()). None when the box is
    empty."""
    fill = None
    for other in others:
        fill = other.shared.copy() if fill is None else fill | other.shared
    box = boxed(own.shared, fill)
    x, y, width, height = box
    if not width:
        return None
    inside = (slice(y, y + height), slice(x, x + width))
    adjusted, shared = own.adjusted[inside].copy(), own.shared[inside]
    left = ~shared
    for other in others:
        if not left.any():
            break
        taken = left & other.shared[inside]
        if taken.any():
            light = lighting(own.adjusted, other.adjusted, own.shared & other.shared)
            adjusted[taken] = in_light(other.adjusted, light, box, taken)
            left &= ~taken
    return Finished(box, adjusted, old[inside].copy(), shared)


def drawn_by(sources: np.ndarray, box: tuple[int, int, int, int], old_size: tuple[int, int],
             shared: np.ndarray) -> dict[str, float]:
    """Of Redrawn's box, the shares of the retake's own pixels drawn by its matches, by its base and by the surfaces
    behind what stands in front, each by the cell of sources it falls in, and the share filled from other retakes."""
    x, y, width, height = box
    rows, columns = sources.shape
    cell_rows = np.minimum((np.arange(y, y + height) + 0.5) * rows / old_size[1], rows - 1).astype(int)
    cell_columns = np.minimum((np.arange(x, x + width) + 0.5) * columns / old_size[0], columns - 1).astype(int)
    by = sources[np.ix_(cell_rows, cell_columns)]
    return {'matches': float(np.mean(shared & (by == BY_MATCHES))), 'base': float(np.mean(shared & (by == BY_BASE))),
            'planes': float(np.mean(shared & (by == BY_PLANES))), 'retakes': float(np.mean(~shared))}


@dataclass
class Other:
    """Another retake of the same visit, to fill Redrawn from: its photo, and the folder its changes are kept in."""
    photo: Path
    folder: Path


def kept_change(folder: Path, kind: str) -> Change | None:
    """The change kept with a class's files; None when the pair has none."""
    path = folder / FILES[kind].change
    if not path.is_file():
        return None
    with np.load(path) as kept:
        return Change(str(kept['method']), homography=kept['homography'] if 'homography' in kept.files else None,
                      lens=float(kept['lens']), warp=kept['warp'] if 'warp' in kept.files else None,
                      sources=kept['sources'] if 'sources' in kept.files else None,
                      new_size=(int(kept['new_size'][0]), int(kept['new_size'][1])))


def best_change(folder: Path) -> Change | None:
    """What lines a retake up best: its Redrawn's change, made only when no change of the whole retake fits, else its
    Reshaped's."""
    change = kept_change(folder, REDRAWN)
    return change if change is not None else kept_change(folder, RESHAPED)


def others_drawn(old: np.ndarray, others: Iterable[Other]) -> list[Drawn]:
    """Each other retake drawn into the old photo's frame by its best change; those without one left out."""
    found = []
    for other in others:
        change = best_change(other.folder)
        picture = drawn(old, upright(other.photo), change) if change is not None else None
        if picture is not None:
            found.append(picture)
    return found


def _encoded(extension: str, image: np.ndarray, *options: int) -> bytes:
    ok, data = cv2.imencode(extension, image, list(options))
    if not ok:
        raise RuntimeError(f'OpenCV could not encode {extension}')
    return data.tobytes()


def _kept(change: Change) -> bytes:
    arrays = {'method': np.array(change.method), 'lens': np.array(change.lens), 'new_size': np.array(change.new_size)}
    if change.homography is not None:
        arrays['homography'] = change.homography
    if change.warp is not None:
        arrays['warp'] = change.warp.astype(np.float32)
    if change.sources is not None:
        arrays['sources'] = change.sources.astype(np.uint8)
    data = io.BytesIO()
    np.savez_compressed(data, **arrays)
    return data.getvalue()


def write(folder: Path, kind: str, picture: Finished, change: Change | None = None) -> None:
    """A class's two pictures, for Redrawn where the retake has pixels of its own in them, and the change that drew it
    when given, each written beside its place and then put there."""
    names = FILES[kind]
    folder.mkdir(parents=True, exist_ok=True)
    files = [(names.picture, _encoded('.jpg', picture.adjusted, cv2.IMWRITE_JPEG_QUALITY, JPEG_QUALITY)),
             (names.old, _encoded('.jpg', picture.old, cv2.IMWRITE_JPEG_QUALITY, JPEG_QUALITY))]
    if kind == REDRAWN:
        files.append((names.own, _encoded('.png', picture.shared.astype(np.uint8) * 255)))
    if change is not None:
        files.append((names.change, _kept(change)))
    for name, data in files:
        part = folder / (name + '.part')
        part.write_bytes(data)
        part.replace(folder / name)


def clear(folder: Path, kind: str) -> None:
    for name in FILES[kind].all:
        (folder / name).unlink(missing_ok=True)


def refill(old_path: Path, new_path: Path, folder: Path, others: Sequence[Other], written: Path) -> dict | None:
    """Redrawn's pictures made again, drawn from both photos by the change kept in folder and filled from the other
    retakes as they are now, written to the folder written: the record's Redrawn box and how its shares were drawn.
    None when the pair has no Redrawn."""
    change = kept_change(folder, REDRAWN)
    if change is None:
        return None
    old = upright(old_path)
    own = drawn(old, upright(new_path), change)
    picture = finished(old, own, others_drawn(old, others)) if own is not None else None
    if picture is None:
        return None
    write(written, REDRAWN, picture)
    return {'box': list(picture.box),
            'drawn': drawn_by(change.sources, picture.box, (old.shape[1], old.shape[0]), picture.shared)}


class Work:
    """Both photos small, gray and contrast-equalized: the old photo side pixels along its long side, the retake as
    wide (at the old photo's scale as taken); the old photo's edge fields kept."""

    def __init__(self, old: np.ndarray, new: np.ndarray, side: int):
        self.old_size = (old.shape[1], old.shape[0])
        self.new_size = (new.shape[1], new.shape[0])
        width = round(side * old.shape[1] / max(old.shape[:2]))
        small_old, self.old_scale = resized(old, width)
        small_new, self.new_scale = resized(new, width)
        self.old = gray(small_old).astype(np.float32)
        self.new = gray(small_new).astype(np.float32)
        self.size = (self.old.shape[1], self.old.shape[0])
        self.old_fields = [field(self.old, blur) for blur in SCORE_BLURS]

    def to_work(self, homography: np.ndarray) -> np.ndarray:
        return scaling(self.old_scale) @ homography @ scaling(1 / self.new_scale)

    def warp(self, homography: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        """The retake drawn into the old photo's frame, and where it has pixels, a few pixels in from its edge."""
        warp = self.to_work(homography)
        warped = cv2.warpPerspective(self.new, warp, self.size, flags=cv2.INTER_LINEAR)
        valid = cv2.warpPerspective(np.ones_like(self.new), warp, self.size, flags=cv2.INTER_NEAREST)
        return warped, cv2.erode(valid, np.ones((9, 9), np.uint8))

    def score(self, homography: np.ndarray) -> float:
        return agreement(self.old_fields, *self.warp(homography))

    def score_change(self, change: Change) -> float:
        """The edges' agreement of the retake drawn by any change, where both photos show."""
        width, height = self.size
        xs, ys = np.meshgrid((np.arange(width, dtype=np.float32) + 0.5) / self.old_scale - 0.5,
                             (np.arange(height, dtype=np.float32) + 0.5) / self.old_scale - 0.5)
        bx, by, inside = change.covers(xs, ys, self.old_size)
        warped = cv2.remap(self.new, (bx + 0.5) * self.new_scale - 0.5, (by + 0.5) * self.new_scale - 0.5,
                           cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT)
        valid = cv2.erode(inside.astype(np.float32), np.ones((9, 9), np.uint8))
        return agreement(self.old_fields, warped, valid)

    def bend(self, homography: np.ndarray) -> np.ndarray | None:
        """ECC from this homography on the two pictures' edge strength, coarse to fine, all eight numbers free; None
        when it does not converge."""
        old_edges, new_edges = edges(self.old), edges(self.new)
        warp = np.linalg.inv(self.to_work(homography))
        warp = (warp / warp[2, 2]).astype(np.float32)
        criteria = (cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 200, 1e-6)
        for blur in ECC_BLURS:
            try:
                _, warp = cv2.findTransformECC(cv2.GaussianBlur(old_edges, (0, 0), blur),
                                               cv2.GaussianBlur(new_edges, (0, 0), blur), warp,
                                               cv2.MOTION_HOMOGRAPHY, criteria, None, 5)
            except cv2.error:
                return None
        bent = scaling(1 / self.old_scale) @ np.linalg.inv(warp.astype(np.float64)) @ scaling(self.new_scale)
        return bent / bent[2, 2]


def search(small: Work, old: Camera, new: Camera) -> list[tuple[float, float, float, float]]:
    """The STARTS surest (turn, tilt, roll, zoom): for each zoom and roll on the grid, the retake drawn into the old
    frame and the shift that lines its edges up with the old photo's best, by FFT; a shift is a turn and a tilt."""
    height, width = small.old.shape
    shape = (2 * height, 2 * width)
    old_spectrum = np.fft.fft2(field(small.old, SEARCH_BLUR), s=shape)
    focal = old.focal * small.old_scale
    reach_x, reach_y = width // 2, height // 2
    near = np.zeros(shape, bool)
    near[:reach_y + 1, :reach_x + 1] = near[:reach_y + 1, -reach_x:] = True
    near[-reach_y:, :reach_x + 1] = near[-reach_y:, -reach_x:] = True
    steps = np.arange(math.ceil(math.log(ZOOMS[0], ZOOM_STEP)), math.floor(math.log(ZOOMS[1], ZOOM_STEP)) + 1)
    found = []
    for zoom in ZOOM_STEP ** steps:
        for roll in np.arange(-ROLLS, ROLLS + ROLL_STEP / 2, ROLL_STEP):
            warped, valid = small.warp(turned(old, new, 0.0, 0.0, float(roll), float(zoom)))
            spectrum = np.fft.fft2(field(warped, SEARCH_BLUR) * valid, s=shape)
            correlation = np.real(np.fft.ifft2(old_spectrum * np.conj(spectrum)))
            iy, ix = np.unravel_index(np.argmax(np.where(near, correlation, -np.inf)), shape)
            guard = np.zeros(shape, bool)
            guard[np.ix_(np.arange(iy - GUARD, iy + GUARD + 1) % shape[0],
                         np.arange(ix - GUARD, ix + GUARD + 1) % shape[1])] = True
            rest = correlation[near & ~guard]
            confidence = (correlation[iy, ix] - rest.mean()) / (rest.std() + 1e-12)
            dy = iy - shape[0] if iy > shape[0] // 2 else iy
            dx = ix - shape[1] if ix > shape[1] // 2 else ix
            found.append((confidence, math.degrees(math.atan(dx / focal)), -math.degrees(math.atan(dy / focal)),
                          float(roll), float(zoom)))
    found.sort(reverse=True)
    return [numbers for _, *numbers in found[:STARTS]]


def matched_turns(old: np.ndarray, new: np.ndarray, old_camera: Camera,
                  new_camera: Camera) -> list[tuple[float, float, float, float]]:
    """For each of MATCHED_TOLERANCES, the turn that puts the most of SIFT's matches within it (fit_turn()), when that
    is at least MATCHED_AGREE of them."""
    small_old, old_scale = resized(old, round(MATCHED_SIDE * old.shape[1] / max(old.shape[:2])))
    small_new, new_scale = resized(new, round(MATCHED_SIDE * new.shape[1] / max(new.shape[:2])))
    old_points, new_points = match(gray(small_old), gray(small_new), MATCHED_FEATURES)
    if len(old_points) < MIN_MATCHES:
        return []
    old_points = (old_points.astype(np.float64) + 0.5) / old_scale - 0.5
    new_points = (new_points.astype(np.float64) + 0.5) / new_scale - 0.5
    diagonal = math.hypot(old.shape[1], old.shape[0])
    found = []
    for share in MATCHED_TOLERANCES:
        tolerance = share * diagonal
        turn = fit_turn(old_camera, new_camera, old_points, new_points, [(0.0, 0.0, 0.0, 1.0)], tolerance)
        held = within(Change(TURN, turned(old_camera, new_camera, *turn)), old_points, new_points, tolerance)
        if round(held * len(old_points)) >= MATCHED_AGREE:
            found.append(turn)
    return found


def refine(work: Work, old: Camera, new: Camera, start, coarsest: int,
           finest: int) -> tuple[tuple[float, float, float, float], float]:
    """(turn, tilt, roll, zoom) from start, refined on the edge measure: each number a step either way, the best kept,
    the steps halved when none does better, from STEPS / coarsest to STEPS / finest; and its score."""
    numbers = np.array([*start[:3], math.log(start[3])])
    steps = np.array(STEPS) / coarsest

    def score(trial: np.ndarray) -> float:
        return work.score(turned(old, new, trial[0], trial[1], trial[2], math.exp(trial[3])))

    best = score(numbers)
    while steps[0] >= STEPS[0] / finest:
        moved = False
        for i in range(4):
            for sign in (1, -1):
                trial = numbers.copy()
                trial[i] += sign * steps[i]
                if not LIMITS[i][0] <= trial[i] <= LIMITS[i][1]:
                    continue
                value = score(trial)
                if value > best:
                    numbers, best, moved = trial, value, True
        if not moved:
            steps = steps / 2
    return (float(numbers[0]), float(numbers[1]), float(numbers[2]), math.exp(numbers[3])), best


def _numbers(change: Change, old_camera: Camera, new_camera: Camera) -> dict:
    """The record's account of the change: the turn's numbers for a turn or a lens curve, the curve, and the
    homography of the three that have one."""
    found = {'turn': None, 'tilt': None, 'roll': None, 'scale': None, 'lens': None, 'homography': None}
    if change.numbers is not None:
        turn, tilt, roll, zoom = change.numbers
        found.update(turn=turn, tilt=tilt, roll=roll, scale=scale_of(old_camera, new_camera, zoom))
    if change.method == LENS or change.lens:
        found['lens'] = change.lens
    if change.homography is not None:
        found['homography'] = [[float(v) for v in row] for row in change.homography]
    return found


def first(old_path: Path, new_path: Path, folder: Path, old_fov: float | None = None,
          new_fov: float | None = None) -> dict:
    """Reshaped by the edges alone, for a pair as it is made: the turn, or ECC's bend of it to one plane, when it lines
    the retake up better than as taken and covers enough of the old frame; its files written to folder, or taken away
    when nothing does. The turn is refined from the search's surest and from the turns SIFT's matches fit, and the
    edges choose among them. Redrawn's files go until the GPU judges the pair again. The record's adjustment."""
    old, new = upright(old_path), upright(new_path)
    old_camera, new_camera = cameras(old, new, old_fov, new_fov)
    matches, points = points_in_common(old, new)
    starts = [*search(Work(old, new, SEARCH_SIDE), old_camera, new_camera),
              *matched_turns(old, new, old_camera, new_camera)]
    rough = Work(old, new, ROUGH_SIDE)
    roughly, _ = max((refine(rough, old_camera, new_camera, start, 1, ROUGH_FINEST) for start in starts),
                     key=lambda found: found[1])
    work = Work(old, new, WORK_SIDE)
    old_size, new_size = work.old_size, work.new_size
    best, score = refine(work, old_camera, new_camera, roughly, 2 * ROUGH_FINEST, FINEST)
    change = Change(TURN, turned(old_camera, new_camera, *best), numbers=best, new_size=new_size)
    bent = work.bend(change.homography)
    if (bent is not None and homography_healthy(bent, old_size, new_size)
            and moved(bent, change.homography, new_size) <= BEND_MOVE * math.hypot(*old_size)):
        bent_score = work.score(bent)
        if bent_score > score + BEND_GAIN * abs(score):
            change, score = Change(PLANE, bent, new_size=new_size), bent_score
    baseline = work.score(scaling(old_size[0] / new_size[0], old_size[1] / new_size[1]))
    covered = coverage(change.homography, old_size, new_size)
    record = {'method': '', 'by': EDGES, 'version': None, 'matches': matches, 'points': points, 'coverage': covered,
              'shared': 0.0, 'box': None, 'agreement': baseline, 'agreement_as_taken': baseline, 'fits': None,
              'tolerance': None, 'matched': None, 'redrawn': None, **_numbers(Change(''), old_camera, new_camera)}
    clear(folder, REDRAWN)
    own = drawn(old, new, change) if score > baseline and covered >= MIN_COVERAGE else None
    picture = finished(old, own) if own is not None else None
    if picture is None:
        clear(folder, RESHAPED)
        return record
    write(folder, RESHAPED, picture, change)
    return {**record, 'method': change.method, 'shared': own.share, 'box': list(picture.box), 'agreement': score,
            **_numbers(change, old_camera, new_camera)}


def cleaned(mask: np.ndarray) -> np.ndarray:
    """The region without specks smaller than PIECE of it, its holes that small filled."""
    region = cv2.morphologyEx(mask.astype(np.uint8), cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))
    smallest = PIECE * mask.size
    for keep in (1, 0):  # first the specks of the region, then the holes in it, which are specks of the rest
        part = (region == keep).astype(np.uint8)
        count, labels, stats, _ = cv2.connectedComponentsWithStats(part, connectivity=4)
        small = [label for label in range(1, count) if stats[label, cv2.CC_STAT_AREA] < smallest]
        region[np.isin(labels, small)] = 1 - keep
    return region


def matched(dense: Dense, old_size: tuple[int, int], new_size: tuple[int, int]) -> np.ndarray:
    """The cells of the dense grid whose matches hold, 1 or 0: those the matcher is sure both photos show, whose match
    lies inside the retake and leads back to within CYCLE of the cell."""
    rows, columns = dense.sure.shape
    xs, ys = cell_centres(rows, columns, old_size)
    bx, by = dense.warp[..., 0], dense.warp[..., 1]
    width, height = new_size
    back_x = on_grid(dense.back[..., 0], bx, by, new_size)
    back_y = on_grid(dense.back[..., 1], bx, by, new_size)
    found = ((dense.sure >= SURE) & (bx >= 0) & (bx <= width - 1) & (by >= 0) & (by <= height - 1)
             & (np.hypot(back_x - xs, back_y - ys) <= CYCLE * math.hypot(*old_size)))
    return cleaned(found)


def completed(warp: np.ndarray, held: np.ndarray, base: Change, old_size: tuple[int, int]) -> np.ndarray:
    """The warp (rows x columns x 2, retake pixels) in the cells held, and elsewhere the base change plus the warp's
    difference from it, carried in from the nearest cells held (push-pull: averaged down a pyramid, then filled back
    up it), fading to nothing far from them."""
    rows, columns = held.shape
    xs, ys = cell_centres(rows, columns, old_size)
    bx, by = base.to_retake(xs, ys, old_size)
    turned_warp = np.stack([bx, by], -1).astype(np.float32)
    weights = held.astype(np.float32)
    levels = [(np.where(held[..., None].astype(bool), warp - turned_warp, 0).astype(np.float32), weights)]
    while min(levels[-1][1].shape) > FILL_COARSEST:
        values, weights = levels[-1]
        levels.append((cv2.pyrDown(values), cv2.pyrDown(weights)))
    values, weights = levels[-1]
    estimate = values / (weights + FADE)[..., None]
    for values, weights in reversed(levels[:-1]):
        coarse = cv2.pyrUp(estimate, dstsize=(weights.shape[1], weights.shape[0]))
        trust = np.clip(weights, 0, 1)[..., None]
        estimate = trust * values / np.maximum(weights, 1e-6)[..., None] + (1 - trust) * coarse
    return turned_warp + estimate


def world_points(distances: Distances, xs: np.ndarray, ys: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """The old photo's world point at its pixels xs, ys, as MapAnything placed it, and whether it has one there: its
    model pixels' points interpolated among those that have one, so none is pulled toward the origin the model gives
    those that have none."""
    us, vs = (part.astype(np.float32) for part in model_pixels(distances.old_cut, xs, ys))
    known = distances.old_mask.astype(np.float32)
    weight = cv2.remap(known, us, vs, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
    points = np.stack([cv2.remap(distances.old_points[..., i] * known, us, vs, cv2.INTER_LINEAR,
                                 borderMode=cv2.BORDER_REPLICATE) for i in range(3)], -1)
    has = cv2.remap(distances.old_mask.astype(np.uint8), us, vs, cv2.INTER_NEAREST,
                    borderMode=cv2.BORDER_REPLICATE) > 0
    return (points / np.maximum(weight, 1e-6)[..., None]).astype(np.float64), has & (weight > 0)


def retake_camera(distances: Distances) -> np.ndarray:
    """The retake's camera matrix in its upright photo's pixels, from MapAnything's in its model's."""
    k = distances.new_intrinsics
    cx, cy = photo_pixels(distances.new_cut, k[0, 2], k[1, 2])
    return np.array([[k[0, 0] / distances.new_cut[0], 0, cx], [0, k[1, 1] / distances.new_cut[1], cy], [0, 0, 1.0]])


def fitted_pose(points: np.ndarray, pixels: np.ndarray, camera: np.ndarray, pose: np.ndarray,
                tolerance: float) -> tuple[np.ndarray, np.ndarray] | None:
    """The retake's camera (rvec, tvec: world to camera) that sees the points (N x 3) where the matches put them,
    pixels (N x 2): RANSAC from MapAnything's pose (camera to world) over up to FIT_POINTS of them, refined on those it
    puts within tolerance; None when fewer than MIN_MATCHES agree."""
    if len(points) < MIN_MATCHES:
        return None
    picked = np.random.default_rng(0).permutation(len(points))[:FIT_POINTS]
    points, pixels = points[picked].astype(np.float64), pixels[picked].astype(np.float64)
    to_camera = pose[:3, :3].T
    rvec, _ = cv2.Rodrigues(to_camera)
    tvec = (-to_camera @ pose[:3, 3]).reshape(3, 1)
    ok, rvec, tvec, inliers = cv2.solvePnPRansac(points, pixels, camera, None, rvec, tvec, useExtrinsicGuess=True,
                                                 iterationsCount=PNP_TRIES, reprojectionError=tolerance,
                                                 confidence=0.999, flags=cv2.SOLVEPNP_ITERATIVE)
    if not ok or inliers is None or len(inliers) < MIN_MATCHES:
        return None
    return cv2.solvePnPRefineLM(points[inliers[:, 0]], pixels[inliers[:, 0]], camera, None, rvec, tvec)


def seen_by(points: np.ndarray, rvec: np.ndarray, tvec: np.ndarray,
            camera: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Where the camera (rvec, tvec: world to camera; camera its matrix) sees the points (... x 3), in its photo's
    pixels (... x 2), and their distance along its axis."""
    rotation, _ = cv2.Rodrigues(rvec)
    local = points @ rotation.T + tvec.ravel()
    depth = local[..., 2]
    ahead = np.maximum(depth, 1e-6)
    seen = np.stack([camera[0, 0] * local[..., 0] / ahead + camera[0, 2],
                     camera[1, 1] * local[..., 1] / ahead + camera[1, 2]], -1)
    return seen.astype(np.float32), depth


def hidden(warp: np.ndarray, depth: np.ndarray, has: np.ndarray, held: np.ndarray, distances: Distances,
           xs: np.ndarray, ys: np.ndarray) -> np.ndarray:
    """The cells, of those whose matches do not hold, where the retake, at the pixel the warp draws there, sees
    something nearer than the old photo's point, or anything at all where the old photo sees sky; in regions of
    HIDDEN_PIECE of the frame or more. depth is the point's distance along the retake's camera fitted to the matches,
    not along MapAnything's: its distances for a photo hold better than where it puts the camera (his sidewalk pair of
    27 October: it put the retake 1.2 m behind where the matches do, and 18% of the frame came out hidden by its
    camera, 0.7% by theirs). Calm water defeats it: MapAnything puts a reflection where what it reflects would stand,
    below the surface, or takes reflected sky for sky, so where the retake's water ripples a patch of it is taken for
    something in front (0.6 to 0.9% of the frame on the 440c3b4ed41c retakes). Neither MapAnything's confidence, at its floor over most of
    an outdoor photo, nor the sky only where it reaches the top of the picture, which let real things in front through
    as well, told the two apart (experiments/rephoto-adjust/regions.py, confidence.py, sky_top.py)."""
    us, vs = (part.astype(np.float32) for part in model_pixels(distances.new_cut, warp[..., 0], warp[..., 1]))
    there = cv2.remap(distances.new_depth, us, vs, cv2.INTER_NEAREST, borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (SKY_WIDTH, SKY_WIDTH))
    sky = cv2.morphologyEx((~distances.old_mask).astype(np.uint8), cv2.MORPH_OPEN, kernel)
    old_us, old_vs = (part.astype(np.float32) for part in model_pixels(distances.old_cut, xs, ys))
    old_sky = cv2.remap(sky, old_us, old_vs, cv2.INTER_NEAREST, borderMode=cv2.BORDER_REPLICATE) > 0
    nearer = ((has & (there > 0) & (there < depth * (1 - DEPTH_TOLERANCE))) | (old_sky & (there > 0))) & ~held
    count, labels, stats, _ = cv2.connectedComponentsWithStats(nearer.astype(np.uint8), connectivity=8)
    big = [label for label in range(1, count) if stats[label, cv2.CC_STAT_AREA] >= HIDDEN_PIECE * nearer.size]
    return np.isin(labels, big)


def _layer_plane_healthy(plane: np.ndarray, points: np.ndarray) -> bool:
    """Whether an old-to-retake layer homography stays ahead of the horizon with positive Jacobian on points (N x 2)."""
    if not np.isfinite(plane).all() or abs(plane[2, 2]) < 1e-12:
        return False
    h = plane / plane[2, 2]
    xs, ys = points[:, 0].astype(np.float64), points[:, 1].astype(np.float64)
    w = h[2, 0] * xs + h[2, 1] * ys + h[2, 2]
    if np.any(w <= 1e-6):
        return False
    nx = (h[0, 0] * xs + h[0, 1] * ys + h[0, 2]) / w
    ny = (h[1, 0] * xs + h[1, 1] * ys + h[1, 2]) / w
    j00 = (h[0, 0] - nx * h[2, 0]) / w
    j01 = (h[0, 1] - nx * h[2, 1]) / w
    j10 = (h[1, 0] - ny * h[2, 0]) / w
    j11 = (h[1, 1] - ny * h[2, 1]) / w
    return bool(np.all(j00 * j11 - j01 * j10 > 0))


def layered(seen: np.ndarray, cells: np.ndarray, xs: np.ndarray, ys: np.ndarray, tolerance: float) -> np.ndarray:
    """seen (the retake's pixels, rows x columns x 2) with the cells drawn as the flat surfaces behind them: up to
    LAYERS locally healthy homographies fitted in turn to where the cells' points are seen (FIT_POINTS of them), each
    on those the ones before put farther than tolerance, while LAYER_SHARE of the cells is left; each cell by the one
    nearest its point. Each point's own distance behind something the old photo does not show stretched that thing into
    swirls; a surface drawn as one plane draws it whole."""
    old = np.stack([xs[cells], ys[cells]], 1).astype(np.float32)
    new = seen[cells].astype(np.float32)
    left = np.ones(len(old), bool)
    planes = []
    while len(planes) < LAYERS and left.sum() >= max(MIN_MATCHES, LAYER_SHARE * len(old)):
        fit = np.flatnonzero(left)
        fit = fit[np.linspace(0, len(fit) - 1, min(len(fit), FIT_POINTS)).astype(int)]
        plane, _ = cv2.findHomography(old[fit], new[fit], cv2.USAC_ACCURATE, tolerance, maxIters=10_000,
                                      confidence=0.9999)
        if plane is None or not _layer_plane_healthy(plane, old[fit]):
            break
        drawn = cv2.perspectiveTransform(old[:, None], plane)[:, 0]
        explained = left & (np.hypot(drawn[:, 0] - new[:, 0], drawn[:, 1] - new[:, 1]) <= tolerance)
        if not explained.any():
            break
        planes.append(plane)
        left &= ~explained
    if not planes:
        return seen
    drawn = np.stack([cv2.perspectiveTransform(old[:, None], plane)[:, 0] for plane in planes])
    nearest = np.argmin(np.hypot(drawn[..., 0] - new[:, 0], drawn[..., 1] - new[:, 1]), axis=0)
    redrawn = seen.copy()
    redrawn[cells] = drawn[nearest, np.arange(len(old))]
    return redrawn


def filled(dense: Dense, held: np.ndarray, turn: Change, distances: Distances, old_size: tuple[int, int],
           new_size: tuple[int, int], fallback: Change | None = None) -> tuple[Change, dict]:
    """The dense match: the matches where they hold, and elsewhere its base with the matches' difference from it
    carried in from the nearest that hold (completed()). The base is MapAnything's points where the retake's camera,
    fitted to the matches, sees them, with the fallback change carried in where the old photo has no distance, when
    they put at least MIN_POINTS_FIT of the matches within BASE_TOLERANCE and at least FIT_GAIN more than the fallback
    change does; otherwise the fallback change alone (the best reshaped change when it beats the turn by FIT_GAIN,
    else the turn). Where the retake sees something nearer than the old photo's point (hidden()), it shows what stands
    in front there, drawn by the surfaces behind it, each as one plane (layered()). It shows all the retake reaches,
    and its sources say which of these drew each cell. With the record's account of it: the base, the share of the
    matches each base put within BASE_TOLERANCE, and the share of the frame where the retake sees something nearer, as
    'hidden'."""
    rows, columns = held.shape
    xs, ys = cell_centres(rows, columns, old_size)
    near = BASE_TOLERANCE * math.hypot(*new_size)

    def fits(field: np.ndarray) -> float:
        return float(np.mean(np.hypot(*(field - dense.warp)[held].T) <= near))

    turned = np.stack(turn.to_retake(xs, ys, old_size), -1).astype(np.float32)
    shares = {TURN: fits(turned)}
    best_global, global_field = turn, turned
    if fallback is not None and fallback.method != TURN:
        fallback_field = np.stack(fallback.to_retake(xs, ys, old_size), -1).astype(np.float32)
        shares[fallback.method] = fits(fallback_field)
        if shares[fallback.method] >= shares[TURN] + FIT_GAIN:
            best_global, global_field = fallback, fallback_field
    world, has = world_points(distances, xs, ys)
    camera = retake_camera(distances)
    pose = fitted_pose(world[held & has], dense.warp[held & has], camera, distances.new_pose, near)
    if pose is not None:
        seen, along = seen_by(world, *pose, camera)
        has &= along > NEAREST
        shares[POINTS] = fits(np.where(has[..., None], seen, global_field))
    if shares.get(POINTS, 0.0) < max(MIN_POINTS_FIT, shares[best_global.method] + FIT_GAIN):
        return (Change(DENSE, warp=completed(dense.warp, held, best_global, old_size),
                       sources=np.where(held, BY_MATCHES, BY_BASE).astype(np.uint8), new_size=new_size),
                {'base': best_global.method, 'base_fits': shares, 'hidden': 0.0})
    base = Change(DENSE, warp=completed(seen, has, best_global, old_size), new_size=new_size)
    warp = completed(dense.warp, held, base, old_size)
    in_front = hidden(warp, along, has, held, distances, xs, ys) & in_frame(warp[..., 0], warp[..., 1], new_size)
    if in_front.any():
        seen = layered(seen, in_front & has, xs, ys, near)
        base = Change(DENSE, warp=completed(seen, has, best_global, old_size), new_size=new_size)
        warp = completed(dense.warp, held, base, old_size)
    sources = np.where(held, BY_MATCHES, np.where(in_front & has, BY_PLANES, BY_BASE)).astype(np.uint8)
    return (Change(DENSE, warp=warp, sources=sources, new_size=new_size),
            {'base': POINTS, 'base_fits': shares, 'hidden': float(in_front.mean())})


def rays(camera: Camera, points: np.ndarray, zoom: np.ndarray | float = 1.0) -> np.ndarray:
    """The unit rays (... x 3) of the camera through its pixels points (... x 2), its lens zoom times as long."""
    focal = camera.focal * np.asarray(zoom)[..., None]
    found = np.concatenate([(points - [camera.width / 2, camera.height / 2]) / focal,
                            np.ones(points.shape[:-1] + (1,))], axis=-1)
    return found / np.linalg.norm(found, axis=-1, keepdims=True)


def overlapping(old_camera: Camera, new_camera: Camera) -> tuple:
    """Search limits for dense matches: turn and tilt as far as the two frames overlap horizontally and vertically
    (never less than LIMITS' own), roll up to DENSE_ROLL_LIMIT, and zoom across DENSE_ZOOM_LIMITS.
    Dense matches measure wider turns, tilts, rolls and focal-length ratios safely without edge-only false matches."""
    across = math.degrees(math.atan(old_camera.width / 2 / old_camera.focal)
                          + math.atan(new_camera.width / 2 / new_camera.focal))
    vertical = math.degrees(math.atan(old_camera.height / 2 / old_camera.focal)
                            + math.atan(new_camera.height / 2 / new_camera.focal))
    turn = max(LIMITS[0][1], across)
    tilt = max(LIMITS[1][1], vertical)
    roll = max(LIMITS[2][1], DENSE_ROLL_LIMIT)
    return ((-turn, turn), (-tilt, tilt), (-roll, roll), DENSE_ZOOM_LIMITS)


def turns_through(old_camera: Camera, new_camera: Camera, old_points: np.ndarray,
                  new_points: np.ndarray, limits=LIMITS) -> np.ndarray:
    """The turn (turn, tilt, roll, zoom) through each pair of matches (old_points and new_points K x 2 x 2): the zoom
    that makes the angle between the pair's two rays in the retake what it is in the old photo, by bisection, then
    the rotation that turns the retake's rays nearest the old photo's (Wahba's problem). K x 4; rows of NaN for pairs
    no zoom within limits explains."""
    old_rays = rays(old_camera, old_points)
    wanted = np.sum(old_rays[:, 0] * old_rays[:, 1], axis=-1)

    def cosine(log_zoom: np.ndarray) -> np.ndarray:
        found = rays(new_camera, new_points, np.exp(log_zoom)[:, None])
        return np.sum(found[:, 0] * found[:, 1], axis=-1)

    low, high = np.full(len(wanted), limits[3][0]), np.full(len(wanted), limits[3][1])
    possible = (cosine(low) <= wanted) & (wanted <= cosine(high))  # a longer lens narrows the angle
    for _ in range(40):
        middle = (low + high) / 2
        narrower = cosine(middle) > wanted
        high, low = np.where(narrower, middle, high), np.where(narrower, low, middle)
    zoom = np.exp((low + high) / 2)
    new_rays = rays(new_camera, new_points, zoom[:, None])
    u, _, vt = np.linalg.svd(np.einsum('kni,knj->kij', old_rays, new_rays))
    flip = np.sign(np.linalg.det(u @ vt))
    rotation = u @ (np.eye(3) * np.stack([np.ones_like(flip), np.ones_like(flip), flip], -1)[:, None, :]) @ vt
    # turned()'s rotation is right(turn) @ up(tilt) @ clockwise(roll), turning the retake's rays into the old photo's.
    tilt = np.degrees(np.arcsin(np.clip(-rotation[:, 1, 2], -1, 1)))
    roll = np.degrees(np.arctan2(rotation[:, 1, 0], rotation[:, 1, 1]))
    turn = np.degrees(np.arctan2(rotation[:, 0, 2], rotation[:, 2, 2]))
    found = np.stack([turn, tilt, roll, zoom], -1)
    inside = possible & np.all([(limits[i][0] <= found[:, i]) & (found[:, i] <= limits[i][1]) for i in range(3)], 0)
    found[~inside] = np.nan
    return found


def turn_shares(old_camera: Camera, new_camera: Camera, turns: np.ndarray, old_points: np.ndarray,
                new_points: np.ndarray, tolerance: float) -> np.ndarray:
    """For each turn (K x 4), the share of the matches it puts within tolerance; 0 for a row of NaN."""
    shares = np.zeros(len(turns))
    for i, numbers in enumerate(turns):
        if not np.isnan(numbers).any():
            shares[i] = within(Change(TURN, turned(old_camera, new_camera, *numbers)), old_points, new_points, tolerance)
    return shares


def fit_turn(old_camera: Camera, new_camera: Camera, old_points: np.ndarray, new_points: np.ndarray, starts,
             tolerance: float, limits=LIMITS) -> tuple[float, float, float, float]:
    """The turn within limits that puts the most matches within tolerance: the best of the starts and the turns
    through TURN_TRIES random pairs of matches, then refined on all of them with a bounded loss, unless that puts
    fewer within."""
    picks = np.random.default_rng(0).integers(0, len(old_points), (TURN_TRIES, 2))
    picks = picks[picks[:, 0] != picks[:, 1]]
    tries = np.concatenate([np.array(starts, float).reshape(-1, 4),
                            turns_through(old_camera, new_camera, old_points[picks], new_points[picks], limits)])
    shares = turn_shares(old_camera, new_camera, tries, old_points, new_points, tolerance)
    best = tuple(float(v) for v in tries[int(np.argmax(shares))])

    def apart(x: np.ndarray) -> np.ndarray:
        change = Change(TURN, turned(old_camera, new_camera, x[0], x[1], x[2], math.exp(x[3])))
        ax, ay = change.to_old(new_points[:, 0], new_points[:, 1])
        return np.concatenate([ax - old_points[:, 0], ay - old_points[:, 1]])

    bounds = ([low for low, _ in limits], [high for _, high in limits])
    fit = least_squares(apart, np.clip([*best[:3], math.log(best[3])], bounds[0], bounds[1]), bounds=bounds,
                        loss='arctan', f_scale=tolerance, x_scale=[1, 1, 1, 0.05])
    refined = (float(fit.x[0]), float(fit.x[1]), float(fit.x[2]), math.exp(fit.x[3]))
    refined_share = turn_shares(old_camera, new_camera, np.array([refined]), old_points, new_points, tolerance)[0]
    return refined if refined_share >= shares.max() else best


def _score_change(change: Change, old_points: np.ndarray, new_points: np.ndarray,
                  tolerance: float) -> tuple[float, float]:
    """(inlier share within tolerance, negative median pixel error) so larger tuples are strictly better."""
    ax, ay = change.to_old(new_points[:, 0].astype(np.float64), new_points[:, 1].astype(np.float64))
    err = np.hypot(ax - old_points[:, 0], ay - old_points[:, 1])
    return float(np.mean(err <= tolerance)), -float(np.median(err))


def fit_lens(old_camera: Camera, new_camera: Camera, old_points: np.ndarray, new_points: np.ndarray,
             start: tuple[float, float, float, float], tolerance: float,
             limits=LIMITS) -> tuple[tuple[float, float, float, float], float]:
    """The turn within limits and the lens curve that put the most matches within tolerance, refined from the turn
    with a Cauchy loss at two scales; never returns a worse inlier share than the starting turn."""
    new_size = (new_camera.width, new_camera.height)
    best_nums, best_k = start, 0.0
    best_score = _score_change(Change(LENS, turned(old_camera, new_camera, *start), lens=0.0, new_size=new_size),
                               old_points, new_points, tolerance)
    if len(old_points) > REFINE_POINTS:
        sub = np.linspace(0, len(old_points) - 1, REFINE_POINTS, dtype=int)
        ref_old, ref_new = old_points[sub], new_points[sub]
    else:
        ref_old, ref_new = old_points, new_points

    def apart(x: np.ndarray) -> np.ndarray:
        change = Change(LENS, turned(old_camera, new_camera, x[0], x[1], x[2], math.exp(x[3])), lens=x[4],
                        new_size=new_size)
        ax, ay = change.to_old(ref_new[:, 0], ref_new[:, 1])
        return np.concatenate([ax - ref_old[:, 0], ay - ref_old[:, 1]])

    bounds = ([*(low for low, _ in limits), -LENS_LIMIT], [*(high for _, high in limits), LENS_LIMIT])
    x0 = np.clip([*start[:3], math.log(start[3]), 0.0], bounds[0], bounds[1])
    scales = (tolerance,) if best_score[0] >= 0.995 else (tolerance, tolerance * 0.5)
    for scale in scales:
        fit = least_squares(apart, x0, bounds=bounds, loss='cauchy', f_scale=scale,
                            x_scale=[1, 1, 1, 0.05, 0.01], max_nfev=60)
        cand_nums = (float(fit.x[0]), float(fit.x[1]), float(fit.x[2]), math.exp(fit.x[3]))
        cand_k = float(fit.x[4])
        cand = Change(LENS, turned(old_camera, new_camera, *cand_nums), lens=cand_k, new_size=new_size)
        score = _score_change(cand, old_points, new_points, tolerance)
        if score[0] > best_score[0] + 1e-6 or (abs(score[0] - best_score[0]) <= 1e-6 and score[1] > best_score[1]):
            best_nums, best_k, best_score = cand_nums, cand_k, score
    return best_nums, best_k


def fit_plane(old_points: np.ndarray, new_points: np.ndarray, old_size: tuple[int, int],
              new_size: tuple[int, int], tolerance: float) -> Change | None:
    """One plane homography fitted by USAC_ACCURATE, polished with Cauchy least-squares in normalized coordinates, and
    optionally paired with a radial lens curve when that brings at least PLANE_LENS_GAIN more matches within tolerance.
    Returns None when no geometrically healthy homography (homography_healthy()) is found."""
    raw, _ = cv2.findHomography(new_points, old_points, cv2.USAC_ACCURATE, tolerance, maxIters=10_000,
                                confidence=0.9999)
    if raw is None or abs(raw[2, 2]) < 1e-12:
        return None
    raw = raw / raw[2, 2]
    if not homography_healthy(raw, old_size, new_size):
        return None
    best = Change(PLANE, raw, lens=0.0, new_size=new_size)
    best_score = _score_change(best, old_points, new_points, tolerance)
    if best_score[0] > 1.0 - 1e-4:
        return best

    if len(old_points) > REFINE_POINTS:
        sub = np.linspace(0, len(old_points) - 1, REFINE_POINTS, dtype=int)
        ref_old, ref_new = old_points[sub], new_points[sub]
    else:
        ref_old, ref_new = old_points, new_points

    # Normalize coordinates to [-1, 1] for well-conditioned non-linear refinement of the 8-DoF homography.
    ow, oh = old_size
    nw, nh = new_size
    to_old_norm = np.array([[2.0 / ow, 0.0, -1.0], [0.0, 2.0 / oh, -1.0], [0.0, 0.0, 1.0]])
    from_old_norm = np.linalg.inv(to_old_norm)
    to_new_norm = np.array([[2.0 / nw, 0.0, -1.0], [0.0, 2.0 / nh, -1.0], [0.0, 0.0, 1.0]])
    h_norm = to_old_norm @ raw @ np.linalg.inv(to_new_norm)
    h_norm = h_norm / h_norm[2, 2]
    h0 = h_norm.ravel()[:8]

    def homography_of(p: np.ndarray) -> np.ndarray:
        hn = np.array([[p[0], p[1], p[2]], [p[3], p[4], p[5]], [p[6], p[7], 1.0]])
        h = from_old_norm @ hn @ to_new_norm
        return h / h[2, 2] if abs(h[2, 2]) > 1e-12 else h

    def apart_plane(p: np.ndarray) -> np.ndarray:
        ax, ay = Change(PLANE, homography_of(p), new_size=new_size).to_old(ref_new[:, 0], ref_new[:, 1])
        return np.concatenate([ax - ref_old[:, 0], ay - ref_old[:, 1]])

    fit = least_squares(apart_plane, h0, loss='cauchy', f_scale=tolerance * 0.5, max_nfev=60)
    polished = homography_of(fit.x)
    if homography_healthy(polished, old_size, new_size):
        cand = Change(PLANE, polished, lens=0.0, new_size=new_size)
        score = _score_change(cand, old_points, new_points, tolerance)
        if score[0] > best_score[0] + 1e-6 or (abs(score[0] - best_score[0]) <= 1e-6 and score[1] > best_score[1]):
            best, best_score, h0 = cand, score, fit.x

    # Try adding a radial lens curve on top of the plane only when enough unmatched pixels remain to gain PLANE_LENS_GAIN.
    if best_score[0] > 1.0 - PLANE_LENS_GAIN:
        return best

    def apart_plane_lens(p: np.ndarray) -> np.ndarray:
        ax, ay = Change(PLANE, homography_of(p[:8]), lens=float(p[8]), new_size=new_size).to_old(
            ref_new[:, 0], ref_new[:, 1])
        return np.concatenate([ax - ref_old[:, 0], ay - ref_old[:, 1]])

    lo = np.append(np.full(8, -np.inf), -LENS_LIMIT)
    hi = np.append(np.full(8, np.inf), LENS_LIMIT)
    fit_k = least_squares(apart_plane_lens, np.append(h0, 0.0), bounds=(lo, hi), loss='cauchy',
                          f_scale=tolerance * 0.5, x_scale=[*([1.0] * 8), 0.05], max_nfev=50)
    h_k = homography_of(fit_k.x[:8])
    if homography_healthy(h_k, old_size, new_size):
        cand_k = Change(PLANE, h_k, lens=float(fit_k.x[8]), new_size=new_size)
        score_k = _score_change(cand_k, old_points, new_points, tolerance)
        if score_k[0] >= best_score[0] + PLANE_LENS_GAIN:
            best = cand_k
    return best


def within(change: Change, old_points: np.ndarray, new_points: np.ndarray, tolerance: float) -> float:
    """The share of the matches the change puts within tolerance of their old points."""
    ax, ay = change.to_old(new_points[:, 0].astype(np.float64), new_points[:, 1].astype(np.float64))
    return float(np.mean(np.hypot(ax - old_points[:, 0], ay - old_points[:, 1]) <= tolerance))


@dataclass
class Judged:
    """RoMa v2's dense matches for a pair as densely() judges by them: the cells whose matches hold, and when they are
    MIN_MATCHED of the old photo's frame or more, the turn, the turn with a lens curve and the healthy plane fitted to
    a sample of them, and the share of the held matches each puts within the tolerance."""
    held: np.ndarray  # rows x columns, bool
    tolerance: float  # pixels of the old photo
    changes: list[Change]  # the turn, the lens curve, then the healthy plane when found; none when too little held
    fits: dict[str, float]  # by method

    @property
    def matched(self) -> float:
        return float(self.held.mean())

    @property
    def fitting(self) -> Change | None:
        """The simplest change that fits FIT_SHARE of the held matches, upgraded to a more general healthy change when
        that puts at least FIT_GAIN more of the matches within tolerance; None when none reaches FIT_SHARE."""
        passing = [change for change in self.changes if self.fits[change.method] >= FIT_SHARE]
        if not passing:
            return None
        chosen = passing[0]
        for candidate in passing[1:]:
            if self.fits[candidate.method] >= self.fits[chosen.method] + FIT_GAIN:
                chosen = candidate
        return chosen


def judged(dense: Dense, old_camera: np.ndarray, new_camera: np.ndarray, old_size: tuple[int, int],
           new_size: tuple[int, int], starts: Sequence[tuple[float, float, float, float]] = ((0.0, 0.0, 0.0, 1.0),)
           ) -> Judged:
    """The dense matches judged, the turn fitted from each of starts (turn, tilt, roll, scale)."""
    tolerance = FIT_TOLERANCE * math.hypot(*old_size)
    held = matched(dense, old_size, new_size).astype(bool)
    if held.mean() < MIN_MATCHED:
        return Judged(held, tolerance, [], {})
    rows, columns = held.shape
    step = max(1, math.ceil(max(rows, columns) / FIT_GRID))
    xs, ys = cell_centres(rows, columns, old_size)
    chosen = held[::step, ::step]
    old_points = np.stack([xs[::step, ::step][chosen], ys[::step, ::step][chosen]], 1).astype(np.float64)
    new_points = dense.warp[::step, ::step][chosen].astype(np.float64)
    picked = np.random.default_rng(0).permutation(len(old_points))[:FIT_POINTS]
    fit_old, fit_new = old_points[picked], new_points[picked]
    limits = overlapping(old_camera, new_camera)
    numbers = fit_turn(old_camera, new_camera, fit_old, fit_new, list(starts), tolerance, limits)
    changes = [Change(TURN, turned(old_camera, new_camera, *numbers), numbers=numbers, new_size=new_size)]
    curved, lens = fit_lens(old_camera, new_camera, fit_old, fit_new, numbers, tolerance, limits)
    changes.append(Change(LENS, turned(old_camera, new_camera, *curved), lens=lens, numbers=curved,
                          new_size=new_size))
    plane = fit_plane(fit_old, fit_new, old_size, new_size, tolerance)
    if plane is not None:
        changes.append(plane)
    return Judged(held, tolerance, changes,
                  {change.method: within(change, old_points, new_points, tolerance) for change in changes})


def densely(old_path: Path, new_path: Path, folder: Path, before: dict, dense: Dense, distances: Distances,
            old_fov: float | None = None, new_fov: float | None = None, others: Sequence[Other] = ()) -> dict:
    """Reshaped and Redrawn judged by RoMa v2's dense matches. Reshaped: the simplest change among the
    turn, the turn with a lens curve, and a geometrically healthy plane (optionally with a lens curve) that fits what
    both photos show (upgrading if a more general change gains at least FIT_GAIN), or else the healthy change that fits
    most. Redrawn, when none fits: the dense match itself, drawn where its matches do not hold by MapAnything's
    distances or the best global change (filled()), filled from the other retakes of its visit, the nearest in time
    first. Their files are written to folder. When the matches say too little is shown in both to judge by, the edges'
    Reshaped stays, and there is no Redrawn. The record's adjustment, Redrawn's account in it as 'redrawn'."""
    old, new = upright(old_path), upright(new_path)
    old_camera, new_camera = cameras(old, new, old_fov, new_fov)
    old_size, new_size = (old.shape[1], old.shape[0]), (new.shape[1], new.shape[0])
    starts = [(0.0, 0.0, 0.0, 1.0)]
    if before.get('turn') is not None:
        starts.append((before['turn'], before['tilt'], before['roll'],
                       before['scale'] / scale_of(old_camera, new_camera, 1.0)))
    judgment = judged(dense, old_camera, new_camera, old_size, new_size, starts)
    held, changes, fits = judgment.held, judgment.changes, judgment.fits
    record = {**before, 'by': DENSE_MATCHES, 'version': VERSION, 'tolerance': judgment.tolerance,
              'matched': judgment.matched, 'fits': fits, 'redrawn': None}
    if not changes:
        return record

    turn = changes[0]
    fitting = judgment.fitting
    reshaped = fitting if fitting is not None else max(changes, key=lambda change: fits[change.method])
    work = Work(old, new, WORK_SIDE)
    own = drawn(old, new, reshaped) if coverage(reshaped, old_size, new_size) >= MIN_COVERAGE else None
    picture = finished(old, own) if own is not None else None
    if picture is None:
        clear(folder, RESHAPED)
        record.update(method='', shared=0.0, box=None, agreement=record['agreement_as_taken'],
                      **_numbers(Change(''), old_camera, new_camera))
    else:
        write(folder, RESHAPED, picture, reshaped)
        record.update(method=reshaped.method, shared=own.share, box=list(picture.box),
                      agreement=work.score_change(reshaped), **_numbers(reshaped, old_camera, new_camera))
    if fitting is not None:
        clear(folder, REDRAWN)
        return record
    fallback = reshaped if picture is not None else turn
    change, account = filled(dense, held, turn, distances, old_size, new_size, fallback=fallback)
    own = drawn(old, new, change)
    picture = finished(old, own, others_drawn(old, others)) if own is not None else None
    if picture is None:
        clear(folder, REDRAWN)
    else:
        write(folder, REDRAWN, picture, change)
        record['redrawn'] = {'box': list(picture.box), 'shared': own.share,
                             'drawn': drawn_by(change.sources, picture.box, old_size, picture.shared), **account,
                             'agreement': work.score_change(change)}
    return record
