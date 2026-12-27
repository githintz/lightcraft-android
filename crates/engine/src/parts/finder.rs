//! Who is on a photo and what can be selected of them: which model has to look at what, in turn,
//! and what its answers mean.

use super::body::{Body, Joints};
use super::face::{self, Face};
use super::grid::{Photo, Plane, Window, inside, ramp};
use super::{Part, Selected, Who};
use crate::removal::people::{Outline, View};
use lightcraft_develop::SegMask;
use lightcraft_develop::segmask::MAX_DETAIL;

/// The models that look at a person.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Model {
    /// RTMPose: 17 joints of a body.
    Pose,
    /// BlazeFace: where faces are.
    Face,
    /// Face Landmarker: 478 points of a face.
    Points,
    /// Selfie multiclass: hair, body skin, face skin, clothes, things worn.
    Regions,
}

/// What a model is to look at next: its input as it takes it, row by row.
#[derive(Clone, Debug)]
pub struct Step {
    pub model: Model,
    pub shape: Vec<usize>,
    pub input: Vec<f32>,
}

/// Somebody on the photo.
#[derive(Clone, Debug, PartialEq)]
pub struct Person {
    /// Left, top, right, bottom: 0 to 1 of the photo.
    pub rect: [f64; 4],
    /// What can be selected of them.
    pub parts: Vec<Part>,
    /// The largest one.
    pub main: bool,
}

/// More people than this aren't looked at one by one: the largest are.
const MOST: usize = 8;
const SURE: f32 = 0.4;
/// Smaller than this (in the picture's pixels, along the longer side), nothing of somebody can be told apart.
const LEAST: f64 = 40.0;
/// A face narrower than this has no single parts.
const LEAST_FACE: f64 = 56.0;
/// Places along the longer side of a person, and of a face.
const BODY_PLACES: usize = 1024;
const FACE_PLACES: usize = 800;
/// Each class of [`Model::Regions`] by its place.
pub(super) const REGIONS: usize = 6;
pub(super) const SIDE: usize = 256;

/// What [`Model::Regions`] said about a square of the photo, and how much its border counts less.
pub(super) struct Look {
    pub rect: [f64; 4],
    /// The share of the half side at which it starts to fade out (2: it doesn't).
    fade: f64,
    classes: Vec<Plane>,
}

/// How sure the looks are of class `c` on the places of `w`: a closer look replaces what it covers.
pub(super) fn class(looks: &[Look], c: usize, w: &Window) -> Plane {
    w.plane(|x, y| {
        let mut v = 0.0;
        for l in looks {
            let r = l.rect;
            let side = r[2] - r[0];
            let (u, t) = ((x - r[0]) / side, (y - r[1]) / side);
            if !(0.0..1.0).contains(&u) || !(0.0..1.0).contains(&t) {
                continue;
            }
            let far = (u - 0.5).abs().max((t - 0.5).abs()) * 2.0;
            let k = ramp(l.fade as f32, l.fade as f32 - 0.25, far as f32);
            let n = l.classes[c].at(u * SIDE as f64 - 0.5, t * SIDE as f64 - 0.5);
            v = n * k + v * (1.0 - k);
        }
        v
    })
}

struct Outlined {
    rect: [f64; 4],
    outline: Outline,
    size: f64,
}

impl Outlined {
    /// How much of the pixel is theirs.
    fn at(&self, x: f64, y: f64) -> f32 {
        let (u, v) = ((x - self.rect[0]) / (self.rect[2] - self.rect[0]), (y - self.rect[1]) / (self.rect[3] - self.rect[1]));
        if !(0.0..1.0).contains(&u) || !(0.0..1.0).contains(&v) {
            return 0.0;
        }
        let (w, h) = (self.outline.width, self.outline.height);
        let (x, y) = ((u * w as f64 - 0.5).max(0.0), (v * h as f64 - 0.5).max(0.0));
        let (x0, y0) = (x as usize, y as usize);
        let (x1, y1) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1));
        let (tx, ty) = ((x - x0 as f64) as f32, (y - y0 as f64) as f32);
        let g = |x: usize, y: usize| f32::from(self.outline.data[y * w + x]) / 255.0;
        (g(x0, y0) * (1.0 - tx) + g(x1, y0) * tx) * (1.0 - ty) + (g(x0, y1) * (1.0 - tx) + g(x1, y1) * tx) * ty
    }
}

/// Where a part is: how much of each place of a window, 0 to 255.
#[derive(Clone)]
struct Piece {
    part: Part,
    window: Window,
    on: Vec<u8>,
}

impl Piece {
    /// `None`: there is too little of it to select.
    fn of(part: Part, window: &Window, p: &Plane, least: f64) -> Option<Piece> {
        let (mut b, w) = ([usize::MAX, usize::MAX, 0, 0], p.width);
        for (i, _) in p.data.iter().enumerate().filter(|(_, v)| **v > 0.04) {
            let (x, y) = (i % w, i / w);
            b = [b[0].min(x), b[1].min(y), b[2].max(x + 1), b[3].max(y + 1)];
        }
        if f64::from(p.sum()) < least || b[2] == 0 {
            return None;
        }
        let b = [b[0].saturating_sub(2), b[1].saturating_sub(2), (b[2] + 2).min(p.width), (b[3] + 2).min(p.height)];
        let (width, height) = (b[2] - b[0], b[3] - b[1]);
        let on = (0..width * height).map(|i| (p.data[(b[1] + i / width) * w + b[0] + i % width].clamp(0.0, 1.0) * 255.0).round() as u8).collect();
        let window = Window { x: window.x + b[0] as f64 * window.scale, y: window.y + b[1] as f64 * window.scale, scale: window.scale, width, height };
        Some(Piece { part, window, on })
    }

    fn at(&self, x: f64, y: f64) -> f32 {
        let (u, v) = self.window.place((x, y));
        if u < -0.5 || v < -0.5 || u > self.window.width as f64 - 0.5 || v > self.window.height as f64 - 0.5 {
            return 0.0;
        }
        let (u, v) = (u.max(0.0), v.max(0.0));
        let (x0, y0) = (u as usize, v as usize);
        let (x1, y1) = ((x0 + 1).min(self.window.width - 1), (y0 + 1).min(self.window.height - 1));
        let (tx, ty) = ((u - x0 as f64) as f32, (v - y0 as f64) as f32);
        let g = |x: usize, y: usize| f32::from(self.on[y * self.window.width + x]) / 255.0;
        (g(x0, y0) * (1.0 - tx) + g(x1, y0) * tx) * (1.0 - ty) + (g(x0, y1) * (1.0 - tx) + g(x1, y1) * tx) * ty
    }

    /// The mean over a place `size` pixels wide.
    fn mean(&self, x: f64, y: f64, size: f64) -> f32 {
        let k = (size / self.window.scale).ceil().clamp(1.0, 6.0) as usize;
        let at = |i: usize| ((i as f64 + 0.5) / k as f64 - 0.5) * size;
        let mut s = 0.0;
        for j in 0..k {
            for i in 0..k {
                s += self.at(x + at(i), y + at(j));
            }
        }
        s / (k * k) as f32
    }
}

/// Which look at a person is next.
enum Next {
    Pose,
    /// The squares of the photo where the face may be, one after the other.
    Face(Vec<[f64; 4]>),
    Points(face::Seen),
    Regions(Vec<([f64; 4], f64)>),
}

/// Looks for the parts of everybody on a photo.
pub struct Finder {
    photo: Photo,
    who: Vec<Outlined>,
    main: usize,
    /// Whose turn it is, and what is known of them.
    now: usize,
    next: Next,
    joints: Option<Joints>,
    face: Option<Face>,
    looks: Vec<Look>,
    found: Vec<Vec<Piece>>,
}

impl Finder {
    /// On `photo` (`width` × `height`, display sRGB, 4 bytes a pixel), where `views` is who a model
    /// outlined on it. `None`: the picture isn't one.
    pub fn new(width: usize, height: usize, rgba: Vec<u8>, views: &[View]) -> Option<Finder> {
        if width == 0 || height == 0 || width.checked_mul(height)?.checked_mul(4)? != rgba.len() {
            return None;
        }
        let photo = Photo { width, height, rgba };
        let (w, h) = (width as f64, height as f64);
        let mut who: Vec<Outlined> = views
            .iter()
            .filter(|v| v.rect[2] - v.rect[0] > 0.99 && v.rect[3] - v.rect[1] > 0.99)
            .flat_map(|v| &v.outlines)
            .filter(|o| o.label == 0 && o.score >= SURE && o.width > 0 && o.height > 0 && o.data.len() == o.width * o.height)
            .filter_map(|o| {
                let rect = [o.rect[0] * w, o.rect[1] * h, o.rect[2] * w, o.rect[3] * h];
                let share = o.data.iter().filter(|v| **v >= 128).count() as f64 / o.data.len() as f64;
                let large = (rect[2] - rect[0]).max(rect[3] - rect[1]) >= LEAST;
                (large && share > 0.02).then(|| Outlined { rect, size: share * (rect[2] - rect[0]) * (rect[3] - rect[1]), outline: o.clone() })
            })
            .collect();
        who.sort_by(|a, b| b.size.total_cmp(&a.size));
        // (one of them outlined twice)
        let mut once: Vec<Outlined> = Vec::new();
        for o in who {
            let own = |x: &Outlined| {
                let r = [o.rect[0].max(x.rect[0]), o.rect[1].max(x.rect[1]), o.rect[2].min(x.rect[2]), o.rect[3].min(x.rect[3])];
                let both = Window::over(r, 48, 1.0);
                let same = if r[2] > r[0] && r[3] > r[1] { f64::from(both.plane(|a, b| if x.at(a, b) > 0.5 && o.at(a, b) > 0.5 { 1.0 } else { 0.0 }).sum()) } else { 0.0 };
                same * both.scale * both.scale > 0.6 * o.size
            };
            if once.len() < MOST && !once.iter().any(own) {
                once.push(o);
            }
        }
        let largest = once.first().map(|o| o.rect);
        let mut who = once;
        who.sort_by(|a, b| (a.rect[0] + a.rect[2]).total_cmp(&(b.rect[0] + b.rect[2])));
        let main = who.iter().position(|o| Some(o.rect) == largest).unwrap_or(0);
        Some(Finder { photo, who, main, now: 0, next: Next::Pose, joints: None, face: None, looks: Vec::new(), found: Vec::new() })
    }

    /// How far it is: 0 to 1.
    pub fn progress(&self) -> f64 {
        if self.who.is_empty() { 1.0 } else { self.now as f64 / self.who.len() as f64 }
    }

    /// What a model has to look at now; `None` when everybody has been looked at.
    pub fn next(&self) -> Option<Step> {
        let o = self.who.get(self.now)?;
        let planes = |c: &[[f32; 3]], f: &dyn Fn(usize, f32) -> f32| (0..3).flat_map(|i| c.iter().map(move |p| (i, p[i]))).map(|(i, v)| f(i, v)).collect::<Vec<f32>>();
        Some(match &self.next {
            Next::Pose => {
                let q = Joints::square(o.rect);
                let size = (q[2] - q[0]) / Joints::WIDTH as f64;
                let c = self.photo.look(Joints::WIDTH, Joints::HEIGHT, size, |x, y| (q[0] + x * size, q[1] + y * size));
                const MEAN: [f32; 3] = [123.675, 116.28, 103.53];
                const STD: [f32; 3] = [58.395, 57.12, 57.375];
                Step { model: Model::Pose, shape: vec![1, 3, Joints::HEIGHT, Joints::WIDTH], input: planes(&c, &|i, v| (v - MEAN[i]) / STD[i]) }
            }
            Next::Face(at) => {
                let q = at.first()?;
                let size = (q[2] - q[0]) / face::FIND_SIDE as f64;
                let c = self.photo.look(face::FIND_SIDE, face::FIND_SIDE, size, |x, y| (q[0] + x * size, q[1] + y * size));
                Step { model: Model::Face, shape: vec![1, 3, face::FIND_SIDE, face::FIND_SIDE], input: planes(&c, &|_, v| v / 127.5 - 1.0) }
            }
            Next::Points(f) => {
                let c = self.photo.look(SIDE, SIDE, f.size() / SIDE as f64, |x, y| f.pixel(x / SIDE as f64, y / SIDE as f64));
                Step { model: Model::Points, shape: vec![1, 3, SIDE, SIDE], input: planes(&c, &|_, v| v / 255.0) }
            }
            Next::Regions(at) => {
                let q = at.first()?.0;
                let size = (q[2] - q[0]) / SIDE as f64;
                let c = self.photo.look(SIDE, SIDE, size, |x, y| (q[0] + x * size, q[1] + y * size));
                Step { model: Model::Regions, shape: vec![1, SIDE, SIDE, 3], input: c.iter().flatten().map(|v| v / 255.0).collect() }
            }
        })
    }

    /// The model's answers to [`Self::next`], in its own order.
    pub fn answer(&mut self, outputs: &[Vec<f32>]) -> Result<(), String> {
        let Some(o) = self.who.get(self.now) else { return Err("nothing was asked".into()) };
        let rect = o.rect;
        let get = |i: usize, n: usize| outputs.get(i).filter(|v| v.len() >= n && v.iter().all(|x| x.is_finite())).ok_or("a model answered something else than it should");
        match &mut self.next {
            Next::Pose => {
                let j = Joints::read(rect, get(0, Joints::COUNT * Joints::WIDTH * 2)?, get(1, Joints::COUNT * Joints::HEIGHT * 2)?);
                self.next = Next::Face(face::places(rect, &j));
                self.joints = Some(j);
            }
            Next::Face(at) => {
                let q = at.remove(0);
                let head = self.joints.as_ref().and_then(Joints::head);
                let seen = face::seen(q, get(0, face::ANCHORS * 16)?, get(1, face::ANCHORS)?, head, |x, y| self.who[self.now].at(x, y));
                match seen {
                    Some(f) => self.next = Next::Points(f),
                    None if at.is_empty() => self.next = self.regions(),
                    None => {}
                }
            }
            Next::Points(f) => {
                // (the point's place in the square, and how deep it is)
                let (points, sure) = (get(0, face::POINTS * 3)?, get(1, 1)?[0]);
                self.face = Face::read(f, points, sure);
                self.next = self.regions();
            }
            Next::Regions(at) => {
                let z = get(0, SIDE * SIDE * REGIONS)?;
                let mut classes = vec![Plane::new(SIDE, SIDE); REGIONS];
                for (i, z) in z.as_chunks::<REGIONS>().0.iter().take(SIDE * SIDE).enumerate() {
                    let top = z.iter().copied().fold(f32::MIN, f32::max);
                    let e = z.map(|v| (v - top).exp());
                    let sum: f32 = e.iter().sum();
                    for (c, e) in classes.iter_mut().zip(e) {
                        c.data[i] = e / sum;
                    }
                }
                let (rect, fade) = at.remove(0);
                self.looks.push(Look { rect, fade, classes });
                if at.is_empty() {
                    let found = self.made();
                    self.found.push(found);
                    self.looks.clear();
                    (self.joints, self.face, self.next) = (None, None, Next::Pose);
                    self.now += 1;
                }
            }
        }
        Ok(())
    }

    /// All of somebody, then closer: what is upper, in the middle and low, and the head.
    fn regions(&self) -> Next {
        let r = self.who[self.now].rect;
        let square = |c: (f64, f64), half: f64| [c.0 - half, c.1 - half, c.0 + half, c.1 + half].map(f64::round);
        let half = ((r[2] - r[0]) * 1.12).max((r[3] - r[1]) * 1.1) / 2.0;
        let mut out = vec![(square(((r[0] + r[2]) / 2.0, (r[1] + r[3]) / 2.0), half), 2.0)];
        // (a square no larger than what the model sees gains nothing from a closer look)
        for (c, half) in self.joints.iter().flat_map(Joints::closer).filter(|c| half * 2.0 > SIDE as f64 && c.1 < half * 0.8) {
            out.push((square(c, half), 0.95));
        }
        if let Some(f) = &self.face {
            let (c, wide) = f.middle();
            if wide * 1.15 < half * 0.9 {
                out.push((square(c, wide * 1.15), 0.95));
            }
        }
        Next::Regions(out)
    }

    /// The parts of the person whose turn it is.
    fn made(&self) -> Vec<Piece> {
        let o = &self.who[self.now];
        let r = o.rect;
        let more = 0.05 * (r[2] - r[0]).max(r[3] - r[1]) + 4.0;
        let mut over = [r[0] - more, r[1] - more, r[2] + more, r[3] + more];
        over = [over[0].max(0.0), over[1].max(0.0), over[2].min(self.photo.width as f64), over[3].min(self.photo.height as f64)];
        let w = Window::over(over, BODY_PLACES, 1.0);
        let grey = grey(&self.photo.window(&w), &w);
        // theirs: the outline a little wider, without what is somebody else's
        let cell = (r[2] - r[0]) / o.outline.width as f64;
        let own = w.plane(|x, y| o.at(x, y));
        let wide = own.clone().map(|v| if v > 0.4 { 1.0 } else { 0.0 }).blur((1.5 * cell / w.scale).max(1.0)).map(|v| ramp(0.02, 0.2, v));
        let others = w.plane(|x, y| self.who.iter().enumerate().filter(|(i, _)| *i != self.now).map(|(_, p)| p.at(x, y)).fold(0.0, f32::max));
        let theirs = wide.with(&own.clone().with(&others, |own, other| (1.0 - (other - own).max(0.0) * 1.6).clamp(0.0, 1.0)), |a, b| a * b);

        let radius = (w.width.max(w.height) / 130).max(2);
        let sharp = |c: usize| class(&self.looks, c, &w).with(&theirs, |a, b| a * b).on_edges(&grey, radius, 2e-4);
        let (hair, skin, face_skin, clothes, worn) = (sharp(1), sharp(2), sharp(3), sharp(4), sharp(5));
        // the outline itself, as sharp as the photo: the model's is soft for a few places around somebody
        let outline = own.map(|v| ramp(0.4, 0.75, v)).on_edges(&grey, radius, 2e-4);
        // whatever of the body is no skin and no hair is dressed (dark clothes in the dark are easily missed)
        let clothes = Body::filled(self.joints.as_ref(), &w, clothes, &outline, &[&hair, &skin, &face_skin, &worn]);
        let person = [&hair, &skin, &face_skin, &clothes, &worn].into_iter().fold(outline.clone(), |a, b| a.with(b, f32::max));

        // the least there has to be of a part, against all of them
        let all = f64::from(person.sum());
        let least = |share: f64| (all * share).max(24.0);
        let mut out = Vec::new();
        let mut put = |part: Part, w: &Window, p: &Plane, least: f64| out.extend(Piece::of(part, w, p, least));

        let face_window = self.face.as_ref().filter(|f| f.width() >= LEAST_FACE).map(|f| (f, f.window(FACE_PLACES)));
        if let Some((f, fw)) = &face_window {
            let seen = self.photo.window(fw);
            let own = fw.plane(|x, y| theirs.at(w.place((x, y)).0, w.place((x, y)).1));
            let skin = class(&self.looks, 3, fw).with(&own, |a, b| a * b);
            for (part, p) in f.parts(fw, &seen, &skin) {
                put(part, fw, &p, f.least(part, fw));
            }
        } else {
            put(Part::FaceSkin, &w, &face_skin, least(0.004));
        }
        put(Part::Hair, &w, &hair, least(0.004));
        for (part, p) in Body::parts(self.joints.as_ref(), &w, &skin, &clothes, &worn, &outline) {
            put(part, &w, &p, least(0.006));
        }
        put(Part::Person, &w, &person, 24.0);
        out.sort_by_key(|p| p.part);
        out
    }

    /// Who is on the photo, from the left (those looked at so far).
    pub fn people(&self) -> Vec<Person> {
        let (w, h) = (self.photo.width as f64, self.photo.height as f64);
        let one = |(i, (o, p)): (usize, (&Outlined, &Vec<Piece>))| Person {
            rect: [o.rect[0] / w, o.rect[1] / h, o.rect[2] / w, o.rect[3] / h],
            parts: Part::all().filter(|part| p.iter().any(|p| part.made_of().contains(&p.part))).collect(),
            main: i == self.main,
        };
        self.who.iter().zip(&self.found).enumerate().map(one).collect()
    }

    fn pieces(&self, parts: &[Part], who: Who) -> Vec<&Piece> {
        let whose = |i: usize| match who {
            Who::Everyone => true,
            Who::Main => i == self.main,
            Who::One(n) => i + 1 == n,
        };
        self.found.iter().enumerate().filter(|(i, _)| whose(*i)).flat_map(|(_, p)| p).filter(|p| parts.iter().any(|q| q.made_of().contains(&p.part))).collect()
    }

    /// `part` of `who`, as a mask keeps it; [`Selected::none`] when there is none.
    pub fn selected(&self, part: Part, who: Who) -> Selected {
        let pieces = self.pieces(&[part], who);
        // a mask has room for a few close-ups: those that need the least room together share one
        let mut groups: Vec<([f64; 4], Vec<&Piece>)> = pieces.into_iter().map(|p| (p.window.rect(), vec![p])).collect();
        let join = |a: [f64; 4], b: [f64; 4]| [a[0].min(b[0]), a[1].min(b[1]), a[2].max(b[2]), a[3].max(b[3])];
        let size = |r: [f64; 4]| (r[2] - r[0]) * (r[3] - r[1]);
        while groups.len() > MAX_DETAIL {
            let pairs = (0..groups.len()).flat_map(|i| (i + 1..groups.len()).map(move |j| (i, j)));
            let cost = |&(i, j): &(usize, usize)| size(join(groups[i].0, groups[j].0)) - size(groups[i].0) - size(groups[j].0);
            let Some((i, j)) = pairs.min_by(|a, b| cost(a).total_cmp(&cost(b))) else { break };
            let (r, p) = groups.remove(j);
            groups[i].0 = join(groups[i].0, r);
            groups[i].1.extend(p);
        }
        let (w, h) = (self.photo.width as f64, self.photo.height as f64);
        let detail = groups
            .into_iter()
            .map(|(r, pieces)| {
                let finest = pieces.iter().map(|p| p.window.scale).fold(f64::MAX, f64::min);
                let side = ((r[2] - r[0]).max(r[3] - r[1]) / finest).ceil().clamp(48.0, 512.0) as usize;
                let (dx, dy) = ((r[2] - r[0]) / side as f64, (r[3] - r[1]) / side as f64);
                let logits: Vec<f32> = (0..side * side)
                    .map(|i| {
                        let (x, y) = (r[0] + ((i % side) as f64 + 0.5) * dx, r[1] + ((i / side) as f64 + 0.5) * dy);
                        let v = pieces.iter().map(|p| p.mean(x, y, dx.max(dy))).fold(0.0, f32::max).clamp(1e-6, 1.0 - 1e-6);
                        (v / (1.0 - v)).ln()
                    })
                    .collect();
                SegMask::from_logits_in(side, &logits, [r[0] / w, r[1] / h, r[2] / w, r[3] / h])
            })
            .collect();
        Selected { detail, ..Selected::none() }
    }

    /// How much of the photo at (`x`, `y`), 0 to 1, belongs to `parts` of `who`.
    pub fn coverage(&self, parts: &[Part], who: Who) -> impl Fn(f64, f64) -> f32 + Sync + use<> {
        let pieces: Vec<Piece> = self.pieces(parts, who).into_iter().cloned().collect();
        let (w, h) = (self.photo.width as f64, self.photo.height as f64);
        move |x, y| pieces.iter().map(|p| p.at(x * w, y * h)).fold(0.0, f32::max)
    }
}

fn grey(c: &[[f32; 3]], w: &Window) -> Plane {
    Plane { width: w.width, height: w.height, data: c.iter().map(|c| (c[0] + c[1] + c[2]) / 765.0).collect() }
}

/// The closed line through `points` as a plane, for the other files.
pub(super) fn drawn(w: &Window, points: &[(f64, f64)]) -> Plane {
    inside(w, points)
}
