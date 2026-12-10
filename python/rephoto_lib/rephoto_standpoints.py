"""
Where the old photo and its retake were taken, from MapAnything's two cameras and its distance to each pixel,
for checking a pair beside its Reshaped and Redrawn renders.

- standpoints(): the retake's camera in the old camera's frame, in metres: how far it stood to the right of the old
  photo's spot, above it and ahead of it, and how far apart; where it looked, turned right and tilted up against the
  old photo; both fields of view as the model saw them; and what of the old photo the retake shows: the share of the
  old frame it sees again, sees hidden behind something nearer, finds gone (it sees farther there), leaves outside its
  view, or that has no distance (the sky).
- Its pictures: plan.png, from above, both photos' points in their own colours, both cameras and what each saw, on a
  grid in metres, each camera's label placed where it covers neither the other's nor a camera; plan-map.png, the same
  points alone on a clear square; visibility.jpg, the old photo coloured by what the retake shows of it; depth.jpg,
  the old photo's distances, near red and far blue.
- distances.npz beside them (Distances): the old photo's points and the retake's camera and distances, by which
  Redrawn (rephoto_adjust.densely) draws what its matches do not reach, and by which Plan.again() draws both plan
  pictures again without the GPU.

MapAnything's metres come from what it learned of scenes, not from a measurement: a scale it misjudges makes every
distance too long or too short by the same factor, and leaves the directions as they are.
"""
import math
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

PLAN = 'plan.png'
PLAN_MAP = 'plan-map.png'
VISIBILITY = 'visibility.jpg'
DEPTH = 'depth.jpg'
DISTANCES = 'distances.npz'
FILES = (PLAN, PLAN_MAP, VISIBILITY, DEPTH, DISTANCES)
# standpoints()'s rules and files; a pair placed by another version is due on the GPU again (2: distances.npz).
VERSION = 2
# A point of the old photo is seen again when the retake's own distance there is within this share of the point's
# distance from the retake; nearer means something stands in front of it, farther that it is gone.
DEPTH_TOLERANCE = 0.08
PICTURE_WIDTH = 1600
PLAN_SIDE = 1000
PLAN_MARGIN = 60
JPEG_QUALITY = 90
# Colours (RGB) of the visibility picture, over the old photo at DIM of its brightness.
SEEN = (40, 200, 80)
HIDDEN = (230, 60, 40)
GONE = (250, 210, 40)
DIM = 0.35
OLD_COLOUR = (200, 30, 30)
RETAKE_COLOUR = (30, 60, 200)
GRID_STEPS = (1, 2, 5, 10, 20, 50, 100, 200, 500)
GRID_COLOUR = (225, 225, 225)
# The plan's text: its labels and the grid's legend, each in a white halo so no point or line beneath cuts it.
FONT = cv2.FONT_HERSHEY_SIMPLEX
TEXT_SCALE = 0.9
TEXT_WEIGHT = 2
HALO = 6
LEGEND_AT = (20, 40)
CAMERA_RADIUS = 9
# A label lies at one of eight spots round its camera, this many pixels from its centre.
LABEL_GAP = 18
# What a label's spot costs: on the other label, on a camera or on the legend, then across a line of a view, then
# ahead of its own camera, where its view is, then over the points, by the share of them it covers.
COVERS_LABEL = 1e8
COVERS_CAMERA = 1e6
OFF_PICTURE = 1e6
CROSSES_LINE = 1e4
AHEAD = 1e3
OVER_POINTS = 3e3
# plan-map.png's points, larger than the plan's, as the maps show it smaller.
MAP_POINT_RADIUS = 2


@dataclass
class View:
    """One photo as MapAnything saw it: its camera (camera to world, OpenCV's axes: x right, y down, z ahead) and
    focal lengths in the model's pixels, and per model pixel its world point, its distance along the camera's axis,
    whether it has one, and its colour (RGB); with how the model's picture was cut from the upright photo: scaled by
    scale_x and scale_y, then cropped from left and top."""
    pose: np.ndarray
    intrinsics: np.ndarray
    points: np.ndarray
    depth: np.ndarray
    mask: np.ndarray
    colours: np.ndarray
    full_size: tuple[int, int]
    scale_x: float
    scale_y: float
    left: int
    top: int

    @property
    def size(self) -> tuple[int, int]:
        return self.depth.shape[1], self.depth.shape[0]

    def fov(self) -> float:
        """Degrees across the whole upright photo, as the model's focal length says."""
        return math.degrees(2 * math.atan(self.full_size[0] * self.scale_x / 2 / self.intrinsics[0, 0]))

    def model_pixels(self, xs: np.ndarray, ys: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        """The model's pixels at the upright photo's pixels xs, ys."""
        return model_pixels((self.scale_x, self.scale_y, self.left, self.top), xs, ys)


def model_pixels(cut, xs: np.ndarray, ys: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """The model's pixels at the upright photo's pixels xs, ys, its picture cut from the photo as cut says:
    (scale_x, scale_y, left, top)."""
    scale_x, scale_y, left, top = cut
    return (xs + 0.5) * scale_x - 0.5 - left, (ys + 0.5) * scale_y - 0.5 - top


def photo_pixels(cut, us: np.ndarray, vs: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """The upright photo's pixels at the model's pixels us, vs: model_pixels() undone."""
    scale_x, scale_y, left, top = cut
    return (us + left + 0.5) / scale_x - 0.5, (vs + top + 0.5) / scale_y - 0.5


def model_colours(picture: np.ndarray, cut, size: tuple[int, int]) -> np.ndarray:
    """The model's picture of the upright photo picture (BGR), size (width, height) cut from it as cut says
    (model_pixels()): its points' colours, RGB."""
    height, width = picture.shape[:2]
    scale_x, scale_y, left, top = cut
    scaled = cv2.resize(cv2.cvtColor(picture, cv2.COLOR_BGR2RGB), (round(width * scale_x), round(height * scale_y)),
                        interpolation=cv2.INTER_AREA)
    left, top = int(left), int(top)
    return np.ascontiguousarray(scaled[top:top + size[1], left:left + size[0]])


@dataclass
class Distances:
    """What the dense adjustment takes of MapAnything's two views: the old photo's world point at each of its model
    pixels and whether it has one (none in the sky, nor along the edges between near and far, which the model leaves
    out); the retake's camera (camera to world) and focal lengths in its model's pixels, and its distance along its
    axis at each, 0 where it has none; and how each model picture was cut from its upright photo (View.model_pixels):
    (scale_x, scale_y, left, top)."""
    old_points: np.ndarray
    old_mask: np.ndarray
    old_cut: np.ndarray
    new_depth: np.ndarray
    new_pose: np.ndarray
    new_intrinsics: np.ndarray
    new_cut: np.ndarray

    @classmethod
    def of(cls, old: View, new: View) -> 'Distances':
        return cls(old_points=old.points.astype(np.float32), old_mask=old.mask,
                   old_cut=np.array([old.scale_x, old.scale_y, old.left, old.top], float),
                   new_depth=np.where(new.mask, new.depth, 0).astype(np.float32), new_pose=new.pose,
                   new_intrinsics=new.intrinsics, new_cut=np.array([new.scale_x, new.scale_y, new.left, new.top], float))

    def save(self, path: Path) -> None:
        part = path.with_name(path.name + '.part.npz')
        np.savez_compressed(part, **vars(self))
        part.replace(path)

    @classmethod
    def load(cls, path: Path) -> 'Distances':
        with np.load(path) as saved:
            return cls(**{name: saved[name] for name in saved.files})


@dataclass
class Plan:
    """What the plan pictures draw, from above in the old camera's frame, in metres (x its right, z ahead of it): a
    third of each photo's points, (n, 2), with their colours (RGB); where the retake's camera stood and the way it
    looked, (x, z); and both fields of view, in degrees."""
    old_points: np.ndarray
    old_colours: np.ndarray
    new_points: np.ndarray
    new_colours: np.ndarray
    moved: np.ndarray
    looking: np.ndarray
    fov_old: float
    fov_retake: float

    @classmethod
    def of(cls, old: View, new: View) -> 'Plan':
        rotation, centre = old.pose[:3, :3], old.pose[:3, 3]

        def flat(points: np.ndarray) -> np.ndarray:
            return ((points - centre) @ rotation)[:, [0, 2]]

        return cls(old_points=flat(old.points[old.mask])[::3], old_colours=old.colours[old.mask][::3],
                   new_points=flat(new.points[new.mask])[::3], new_colours=new.colours[new.mask][::3],
                   moved=flat(new.pose[:3, 3][None])[0], looking=(rotation.T @ new.pose[:3, :3][:, 2])[[0, 2]],
                   fov_old=old.fov(), fov_retake=new.fov())

    @classmethod
    def again(cls, distances: Distances, old_picture: np.ndarray, new_picture: np.ndarray, fov_old: float,
              fov_retake: float) -> 'Plan':
        """The plan from what distances.npz keeps and both photos upright (BGR), without the GPU. MapAnything's world
        is the old photo's camera (on 50 pairs, within 7 cm and 0.03 degrees), so the old points are in its frame as
        they are; the retake's are its distances through its focal lengths, moved by its camera."""
        size = (distances.old_mask.shape[1], distances.old_mask.shape[0])
        old_colours = model_colours(old_picture, distances.old_cut, size)
        depth = distances.new_depth
        height, width = depth.shape
        us, vs = np.meshgrid(np.arange(width), np.arange(height))
        k = distances.new_intrinsics
        seen = np.stack([(us - k[0, 2]) / k[0, 0] * depth, (vs - k[1, 2]) / k[1, 1] * depth, depth], -1)
        rotation, centre = distances.new_pose[:3, :3], distances.new_pose[:3, 3]
        new_mask = depth > 0
        new_points = seen[new_mask] @ rotation.T + centre
        new_colours = model_colours(new_picture, distances.new_cut, (width, height))
        return cls(old_points=distances.old_points[distances.old_mask][:, [0, 2]][::3],
                   old_colours=old_colours[distances.old_mask][::3],
                   new_points=new_points[:, [0, 2]][::3], new_colours=new_colours[new_mask][::3],
                   moved=centre[[0, 2]].astype(np.float64), looking=rotation[:, 2][[0, 2]].astype(np.float64),
                   fov_old=fov_old, fov_retake=fov_retake)

    def square(self) -> tuple[np.ndarray, float]:
        """The middle (x, z) and the side in metres of the square both plan pictures show: the points but the
        farthest 1% each way, and both cameras, with PLAN_MARGIN round them."""
        every = np.concatenate([self.old_points, self.new_points])
        if not len(every):
            every = np.zeros((1, 2))
        low = np.minimum(np.percentile(every, 1, axis=0), np.minimum(0, self.moved))
        high = np.maximum(np.percentile(every, 99, axis=0), np.maximum(0, self.moved))
        span = float(max(high - low)) + 10.0
        return (low + high) / 2, span * PLAN_SIDE / (PLAN_SIDE - 2 * PLAN_MARGIN)


def visibility(old: View, new: View) -> np.ndarray:
    """What the retake shows of each of the old photo's model pixels: 0 no distance in one photo or the other, 1 outside
    its view, 2 seen again, 3 hidden behind something nearer, 4 gone."""
    rotation, centre = new.pose[:3, :3], new.pose[:3, 3]
    in_new = (old.points.reshape(-1, 3) - centre) @ rotation
    z = in_new[:, 2]
    ahead = np.maximum(z, 1e-6)
    u = new.intrinsics[0, 0] * in_new[:, 0] / ahead + new.intrinsics[0, 2]
    v = new.intrinsics[1, 1] * in_new[:, 1] / ahead + new.intrinsics[1, 2]
    width, height = new.size
    inside = (z > 0.1) & (u >= 0) & (u <= width - 1) & (v >= 0) & (v <= height - 1)
    there = cv2.remap(np.where(new.mask, new.depth, 0).astype(np.float32), u.reshape(old.depth.shape).astype(np.float32),
                      v.reshape(old.depth.shape).astype(np.float32), cv2.INTER_NEAREST).ravel()
    kinds = np.where(inside, 2, 1)
    kinds[inside & (there <= 0)] = 0
    kinds[inside & (there > 0) & (there < z * (1 - DEPTH_TOLERANCE))] = 3
    kinds[inside & (there > z * (1 + DEPTH_TOLERANCE))] = 4
    kinds[~old.mask.ravel()] = 0
    return kinds.reshape(old.depth.shape).astype(np.uint8)


def standpoints(old: View, new: View) -> dict:
    """The record's standpoints: where the retake stood and looked against the old photo, and what it shows of it."""
    rotation = old.pose[:3, :3]
    moved = rotation.T @ (new.pose[:3, 3] - old.pose[:3, 3])
    axis = rotation.T @ new.pose[:3, :3][:, 2]
    kinds = visibility(old, new)
    share = {name: float(np.mean(kinds == value))
             for value, name in enumerate(('unknown', 'outside', 'seen', 'hidden', 'gone'))}
    return {
        'version': VERSION,
        'apart': float(np.linalg.norm(moved)),
        'right': float(moved[0]),
        'up': float(-moved[1]),
        'ahead': float(moved[2]),
        'turn': math.degrees(math.atan2(axis[0], axis[2])),
        'tilt': math.degrees(math.asin(max(-1.0, min(1.0, -axis[1])))),
        'fov_old': old.fov(),
        'fov_retake': new.fov(),
        **share,
    }


def _on_photo(view: View, values: np.ndarray, width: int) -> np.ndarray:
    """A model-sized picture of values drawn over the upright photo width pixels wide, nearest; -1 off the model's."""
    full_width, full_height = view.full_size
    height = round(full_height * width / full_width)
    xs, ys = np.meshgrid((np.arange(width) + 0.5) * full_width / width - 0.5,
                         (np.arange(height) + 0.5) * full_height / height - 0.5)
    u, v = view.model_pixels(xs, ys)
    u, v = np.rint(u).astype(int), np.rint(v).astype(int)
    model_width, model_height = view.size
    inside = (u >= 0) & (u < model_width) & (v >= 0) & (v < model_height)
    picked = values[np.clip(v, 0, model_height - 1), np.clip(u, 0, model_width - 1)].astype(np.int16)
    return np.where(inside[..., None] if picked.ndim == 3 else inside, picked, -1)


def _photo(rgb: np.ndarray) -> np.ndarray:
    height = round(rgb.shape[0] * PICTURE_WIDTH / rgb.shape[1])
    return cv2.resize(rgb, (PICTURE_WIDTH, height), interpolation=cv2.INTER_AREA)


def visibility_picture(old: View, new: View, old_rgb: np.ndarray) -> np.ndarray:
    """The old photo dimmed, green where the retake sees it again, red where something nearer hides it, yellow where
    it is gone. RGB."""
    picture = _photo(old_rgb).astype(np.float32)
    kinds = _on_photo(old, visibility(old, new), PICTURE_WIDTH)
    out = picture * DIM
    for value, colour in ((2, SEEN), (3, HIDDEN), (4, GONE)):
        here = kinds == value
        out[here] = 0.5 * picture[here] + 0.5 * np.array(colour, np.float32)
    return out.clip(0, 255).astype(np.uint8)


def depth_picture(old: View) -> np.ndarray:
    """The old photo's distances, near red and far blue between the 2nd and 98th percentile, black without one. RGB."""
    known = old.depth[old.mask]
    if known.size == 0:
        return np.zeros((round(old.full_size[1] * PICTURE_WIDTH / old.full_size[0]), PICTURE_WIDTH, 3), np.uint8)
    near, far = np.percentile(known, 2), np.percentile(known, 98)
    level = (1 - np.clip((old.depth - near) / max(far - near, 1e-6), 0, 1)) * 255
    coloured = cv2.cvtColor(cv2.applyColorMap(level.astype(np.uint8), cv2.COLORMAP_TURBO), cv2.COLOR_BGR2RGB)
    coloured[~old.mask] = 0
    drawn = _on_photo(old, coloured, PICTURE_WIDTH)
    return np.where(drawn < 0, 0, drawn).astype(np.uint8)


def _grid_step(span: float) -> int:
    """Metres between grid lines: the smallest of GRID_STEPS that draws at most 10 across span."""
    return next((step for step in GRID_STEPS if span / step <= 10), GRID_STEPS[-1])


def _placer(middle: np.ndarray, side: float):
    """The plan pictures' pixel of a point (x, z) in metres, the square of side metres round middle filling them."""
    scale = PLAN_SIDE / side

    def at(x: float, z: float) -> tuple[int, int]:
        return int(PLAN_SIDE / 2 + (x - middle[0]) * scale), int(PLAN_SIDE / 2 - (z - middle[1]) * scale)
    return at


def _draw_points(canvas: np.ndarray, plan: Plan, at, radius: int) -> None:
    """The retake's points, then the old photo's over them, each in its colour, opaque on a picture with alpha."""
    alpha = (255,) if canvas.shape[2] == 4 else ()
    for points, colours in ((plan.new_points, plan.new_colours), (plan.old_points, plan.old_colours)):
        for (x, z), colour in zip(points, colours):
            cv2.circle(canvas, at(x, z), radius, (*(int(c) for c in colour), *alpha), -1)


def _text_size(text: str) -> tuple[int, int, int]:
    """(width, height above the baseline, depth below it) of the plan's text in pixels."""
    (width, height), below = cv2.getTextSize(text, FONT, TEXT_SCALE, TEXT_WEIGHT)
    return width, height, below


def _text(canvas: np.ndarray, text: str, left: float, top: float, colour) -> None:
    """text with its box's top left at left, top, in a white halo."""
    origin = (round(left), round(top) + _text_size(text)[1])
    cv2.putText(canvas, text, origin, FONT, TEXT_SCALE, (255, 255, 255), TEXT_WEIGHT + 2 * HALO, cv2.LINE_AA)
    cv2.putText(canvas, text, origin, FONT, TEXT_SCALE, colour, TEXT_WEIGHT, cv2.LINE_AA)


def _grown(box, by: float) -> tuple[float, float, float, float]:
    return box[0] - by, box[1] - by, box[2] + by, box[3] + by


def _overlap(a, b) -> float:
    """The area two boxes (left, top, right, bottom) share."""
    return max(0.0, min(a[2], b[2]) - max(a[0], b[0])) * max(0.0, min(a[3], b[3]) - max(a[1], b[1]))


def _covers_camera(box, where) -> bool:
    """Whether a label's box, with its halo, comes onto the camera's dot at where."""
    dx = max(box[0] - where[0], 0, where[0] - box[2])
    dy = max(box[1] - where[1], 0, where[1] - box[3])
    return math.hypot(dx, dy) < CAMERA_RADIUS + HALO


def _crosses(box, start, end) -> bool:
    """Whether the line from start to end runs through the box."""
    along = np.linspace(0, 1, 128)
    xs, ys = start[0] + (end[0] - start[0]) * along, start[1] + (end[1] - start[1]) * along
    return bool(np.any((xs >= box[0]) & (xs <= box[2]) & (ys >= box[1]) & (ys <= box[3])))


def _points_share(busy: np.ndarray, box) -> float:
    """The share of the box over drawn points, busy being their summed-area table (cv2.integral)."""
    left, top = max(0, int(box[0])), max(0, int(box[1]))
    right, bottom = min(PLAN_SIDE, int(box[2])), min(PLAN_SIDE, int(box[3]))
    if right <= left or bottom <= top:
        return 0.0
    drawn = busy[bottom, right] - busy[top, right] - busy[bottom, left] + busy[top, left]
    return float(drawn) / ((right - left) * (bottom - top))


def _spots(where, width: int, height: int) -> list[tuple[tuple[float, float, float, float], np.ndarray]]:
    """The eight boxes a label width x height may take round a camera's dot at where, LABEL_GAP from its centre:
    right, below right, below, and on round; each with its way from the camera (x right, y down)."""
    x, y = where
    gap, slant = LABEL_GAP, LABEL_GAP * math.sqrt(0.5)
    corners = (((x + gap, y - height / 2), (1, 0)), ((x + slant, y + slant), (1, 1)),
               ((x - width / 2, y + gap), (0, 1)), ((x - slant - width, y + slant), (-1, 1)),
               ((x - gap - width, y - height / 2), (-1, 0)), ((x - slant - width, y - slant - height), (-1, -1)),
               ((x - width / 2, y - gap - height), (0, -1)), ((x + slant, y - slant - height), (1, -1)))
    return [((left, top, left + width, top + height), np.array(way, float) / math.hypot(*way))
            for (left, top), way in corners]


def label_boxes(cameras: list[tuple[tuple[int, int], tuple[float, float], str]], lines: list, legend,
                busy: np.ndarray) -> list[tuple[float, float, float, float]]:
    """Each camera's label box (left, top, right, bottom): of the eight spots round each camera (_spots), the two
    that cost least together, as the costs above say, so neither label covers the other, a camera or the legend
    while another spot does not. cameras: (dot, the way it looked in metres (x right, z ahead), label); lines: each
    view's edges as (start, end) pixels; busy: the drawn points' summed-area table."""
    priced = []
    for where, looking, label in cameras:
        width, height, below = _text_size(label)
        ahead = np.array([looking[0], -looking[1]], float)
        ahead /= max(float(np.linalg.norm(ahead)), 1e-9)
        costs = []
        for box, way in _spots(where, width, height + below):
            halo = _grown(box, HALO)
            cost = OFF_PICTURE * (halo[0] < 0 or halo[1] < 0 or halo[2] > PLAN_SIDE or halo[3] > PLAN_SIDE)
            cost += COVERS_CAMERA * sum(_covers_camera(box, dot) for dot, _, _ in cameras)
            cost += COVERS_CAMERA * (_overlap(halo, legend) > 0)
            cost += CROSSES_LINE * sum(_crosses(halo, *line) for line in lines)
            cost += AHEAD * (1 + float(way @ ahead)) / 2
            cost += OVER_POINTS * _points_share(busy, box)
            costs.append((box, cost))
        priced.append(costs)
    old, new = min(((a, b) for a in priced[0] for b in priced[1]),
                   key=lambda two: two[0][1] + two[1][1] + COVERS_LABEL * (_overlap(_grown(two[0][0], 2 * HALO),
                                                                                    two[1][0]) > 0))
    return [old[0], new[0]]


def plan_picture(plan: Plan, old_label: str, new_label: str) -> np.ndarray:
    """From above, in the old camera's frame (its right to the right, ahead up): both photos' points in their colours,
    the retake's first and the old photo's over them, both cameras and the edges of what each saw, each camera
    labelled where it covers least (label_boxes). RGB."""
    middle, side = plan.square()
    span = side * (PLAN_SIDE - 2 * PLAN_MARGIN) / PLAN_SIDE
    at = _placer(middle, side)
    canvas = np.full((PLAN_SIDE, PLAN_SIDE, 3), 255, np.uint8)
    step = _grid_step(span)
    for line in range(math.floor((middle[0] - span) / step), math.ceil((middle[0] + span) / step) + 1):
        cv2.line(canvas, at(line * step, middle[1] - span), at(line * step, middle[1] + span), GRID_COLOUR, 1)
    for line in range(math.floor((middle[1] - span) / step), math.ceil((middle[1] + span) / step) + 1):
        cv2.line(canvas, at(middle[0] - span, line * step), at(middle[0] + span, line * step), GRID_COLOUR, 1)
    _draw_points(canvas, plan, at, 1)
    busy = cv2.integral((canvas.min(axis=2) < 200).astype(np.uint8))
    cameras = (((0.0, 0.0), (0.0, 1.0), plan.fov_old, OLD_COLOUR, old_label),
               (tuple(plan.moved), tuple(plan.looking), plan.fov_retake, RETAKE_COLOUR, new_label))
    lines = []
    for where, looking, fov, colour, _ in cameras:
        heading = math.atan2(looking[0], looking[1])
        for side_of in (-1, 1):
            edge = heading + side_of * math.radians(fov / 2)
            end = at(where[0] + span / 3 * math.sin(edge), where[1] + span / 3 * math.cos(edge))
            cv2.line(canvas, at(*where), end, colour, 3, cv2.LINE_AA)
            lines.append((at(*where), end))
    for where, _, _, colour, _ in cameras:
        cv2.circle(canvas, at(*where), CAMERA_RADIUS, colour, -1, cv2.LINE_AA)
    legend = f'Grid: {step} m'
    width, height, below = _text_size(legend)
    legend_box = (LEGEND_AT[0], LEGEND_AT[1] - height, LEGEND_AT[0] + width, LEGEND_AT[1] + below)
    _text(canvas, legend, legend_box[0], legend_box[1], (0, 0, 0))
    boxes = label_boxes([(at(*where), looking, label) for where, looking, _, _, label in cameras], lines,
                        _grown(legend_box, HALO), busy)
    for box, (_, _, _, colour, label) in zip(boxes, cameras):
        _text(canvas, label, box[0], box[1], colour)
    return canvas


def map_picture(plan: Plan) -> np.ndarray:
    """The plan's points alone, on a clear square as large as plan.png's: what the maps lay where the photos were
    taken, by the square write_plan() records. RGBA."""
    middle, side = plan.square()
    canvas = np.zeros((PLAN_SIDE, PLAN_SIDE, 4), np.uint8)
    _draw_points(canvas, plan, _placer(middle, side), MAP_POINT_RADIUS)
    return canvas


def _write(path: Path, picture: np.ndarray) -> None:
    """An RGB picture, or with alpha RGBA, written in the format its name says, whole or not at all."""
    options = [cv2.IMWRITE_JPEG_QUALITY, JPEG_QUALITY] if path.suffix == '.jpg' else []
    turned = cv2.COLOR_RGBA2BGRA if picture.shape[2] == 4 else cv2.COLOR_RGB2BGR
    ok, data = cv2.imencode(path.suffix, cv2.cvtColor(picture, turned), options)
    if not ok:
        raise RuntimeError(f'OpenCV could not encode {path.name}')
    part = path.with_name(path.name + '.part')
    part.write_bytes(data.tobytes())
    part.replace(path)


def write_plan(folder: Path, plan: Plan, old_label: str, new_label: str) -> dict:
    """plan.png and plan-map.png written to the pair's folder; the record's square they show, in the old camera's
    frame: {'centre': [x, z], 'side': metres}, x to its right and z ahead of it."""
    _write(folder / PLAN, plan_picture(plan, old_label, new_label))
    _write(folder / PLAN_MAP, map_picture(plan))
    middle, side = plan.square()
    return {'centre': [float(middle[0]), float(middle[1])], 'side': float(side)}


def write(folder: Path, old: View, new: View, old_picture: np.ndarray, old_label: str, new_label: str) -> dict:
    """The pictures and the distances written to the pair's folder, old_picture the old photo upright (BGR); the
    record's standpoints, with the plan pictures' square."""
    found = standpoints(old, new)
    found['plan'] = write_plan(folder, Plan.of(old, new), old_label, new_label)
    _write(folder / VISIBILITY, visibility_picture(old, new, cv2.cvtColor(old_picture, cv2.COLOR_BGR2RGB)))
    _write(folder / DEPTH, depth_picture(old))
    Distances.of(old, new).save(folder / DISTANCES)
    return found
