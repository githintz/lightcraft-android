//! What is where on a face: from the 478 points a model puts on it, and the photo itself.

use super::Part;
use super::body::Joints;
use super::finder::drawn;
use super::grid::{Plane, Window, ramp, smooth};

type At = (f64, f64);

/// Side of the picture the face finder sees.
pub const FIND_SIDE: usize = 128;
/// The places it answers for: two on each of 16 × 16, six on each of 8 × 8.
pub const ANCHORS: usize = 896;
pub const POINTS: usize = 478;

pub(super) const LIPS: [usize; 20] = [61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291, 409, 270, 269, 267, 0, 37, 39, 40, 185];
pub(super) const MOUTH: [usize; 20] = [78, 95, 88, 178, 87, 14, 317, 402, 318, 324, 308, 415, 310, 311, 312, 13, 82, 81, 80, 191];
/// Each eye's rim: the lower lid from corner to corner, then the upper.
pub(super) const EYES: [[usize; 16]; 2] =
    [[33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246], [263, 249, 390, 373, 374, 380, 381, 382, 362, 398, 384, 385, 386, 387, 388, 466]];
pub(super) const BROWS: [[usize; 10]; 2] = [[46, 53, 52, 65, 55, 107, 66, 105, 63, 70], [276, 283, 282, 295, 285, 336, 296, 334, 293, 300]];
/// No skin counts as smoother than this (a blurred cheek would make any grain a beard).
const LEAST_ROUGH: f32 = 0.008;
/// The middle of each iris; the four after it are on its rim.
pub(super) const IRIS: [usize; 2] = [468, 473];
pub(super) const NOSE: usize = 2;
pub(super) const CHIN: usize = 152;
pub(super) const CHEEKS: [usize; 2] = [50, 280];

/// A face the finder saw: its square, turned as the head is.
pub struct Seen {
    middle: At,
    side: f64,
    turn: f64,
}

impl Seen {
    pub fn size(&self) -> f64 {
        self.side
    }

    /// The pixel at (`u`, `v`), 0 to 1 of the square.
    pub fn pixel(&self, u: f64, v: f64) -> At {
        let (x, y) = ((u - 0.5) * self.side, (v - 0.5) * self.side);
        let (s, c) = self.turn.sin_cos();
        (self.middle.0 + x * c - y * s, self.middle.1 + x * s + y * c)
    }
}

/// The squares in which the face of somebody in `r` is looked for, the likeliest first.
pub fn places(r: [f64; 4], joints: &Joints) -> Vec<[f64; 4]> {
    let square = |c: At, half: f64| [c.0 - half, c.1 - half, c.0 + half, c.1 + half];
    let (w, h) = (r[2] - r[0], r[3] - r[1]);
    let mut out = Vec::new();
    if let Some((c, span)) = joints.head() {
        out.push(square(c, span.max(w * 0.12) * 1.6));
    }
    if h > w * 1.3 {
        out.push(square(((r[0] + r[2]) / 2.0, r[1] + w / 2.0), w * 0.55));
    }
    out.push(square(((r[0] + r[2]) / 2.0, (r[1] + r[3]) / 2.0), w.max(h) * 0.55));
    out
}

/// The face in square `q`, from the finder's answer: the one at the `head`, if that is known, which
/// is on the person (`own`).
pub fn seen(q: [f64; 4], boxes: &[f32], scores: &[f32], head: Option<(At, f64)>, own: impl Fn(f64, f64) -> f32) -> Option<Seen> {
    let side = q[2] - q[0];
    let anchors = [(16, 2), (8, 6)].into_iter().flat_map(|(n, each)| (0..n * n * each).map(move |i| (((i / each % n) as f64 + 0.5) / n as f64, ((i / each / n) as f64 + 0.5) / n as f64)));
    struct One {
        sure: f64,
        /// The middle, the two eyes, and the size, in pixels.
        at: [At; 3],
        size: f64,
    }
    let mut all: Vec<One> = anchors
        .zip(boxes.as_chunks::<16>().0)
        .zip(scores)
        .filter_map(|((a, b), s)| {
            let sure = 1.0 / (1.0 + (-f64::from(*s)).exp());
            let n = |i: usize| f64::from(b[i]) / FIND_SIDE as f64;
            let p = |i: usize| (q[0] + (n(i) + a.0) * side, q[1] + (n(i + 1) + a.1) * side);
            (sure >= 0.5).then(|| One { sure, at: [p(0), p(4), p(6)], size: n(2).max(n(3)) * side })
        })
        .filter(|o| o.size > 4.0)
        .collect();
    all.sort_by(|a, b| b.sure.total_cmp(&a.sure));
    // those of one face are one, each counting as much as it is sure
    let mut faces: Vec<One> = Vec::new();
    while !all.is_empty() {
        let (c, near) = (all[0].at[0], all[0].size * 0.5);
        let (same, rest): (Vec<One>, Vec<One>) = all.into_iter().partition(|o| (o.at[0].0 - c.0).abs().max((o.at[0].1 - c.1).abs()) < near);
        let n: f64 = same.iter().map(|o| o.sure).sum();
        let mean = |f: &dyn Fn(&One) -> f64| same.iter().map(|o| f(o) * o.sure).sum::<f64>() / n;
        faces.push(One { sure: same[0].sure, at: std::array::from_fn(|i| (mean(&|o| o.at[i].0), mean(&|o| o.at[i].1))), size: mean(&|o| o.size) });
        all = rest;
    }
    let off = |o: &One| head.map_or(0.0, |(h, _)| (o.at[0].0 - h.0).hypot(o.at[0].1 - h.1) / o.size);
    let f = faces.into_iter().filter(|o| own(o.at[0].0, o.at[0].1) > 0.3 && off(o) < 1.2).max_by(|a, b| (a.sure - off(a)).total_cmp(&(b.sure - off(b))))?;
    let turn = (f.at[2].1 - f.at[1].1).atan2(f.at[2].0 - f.at[1].0);
    Some(Seen { middle: f.at[0], side: f.size * 1.5, turn })
}

/// A face's points, in the photo's pixels.
pub struct Face {
    at: Vec<At>,
}

impl Face {
    /// `None`: the model doesn't take it for a face.
    pub fn read(seen: &Seen, points: &[f32], sure: f32) -> Option<Face> {
        if sure < 0.0 {
            return None;
        }
        let top = points.iter().copied().fold(0.0, f32::max);
        // (some copies of the model answer in pixels of their picture, some from 0 to 1)
        let of = if top < 3.0 { 1.0 } else { 256.0 };
        let at = points.as_chunks::<3>().0.iter().take(POINTS).map(|p| seen.pixel(f64::from(p[0]) / of, f64::from(p[1]) / of)).collect();
        Some(Face { at })
    }

    fn bounds(&self) -> [f64; 4] {
        self.at.iter().fold([f64::MAX, f64::MAX, f64::MIN, f64::MIN], |b, p| [b[0].min(p.0), b[1].min(p.1), b[2].max(p.0), b[3].max(p.1)])
    }

    /// Its middle, and its longer side.
    pub fn middle(&self) -> (At, f64) {
        let b = self.bounds();
        (((b[0] + b[2]) / 2.0, (b[1] + b[3]) / 2.0), (b[2] - b[0]).max(b[3] - b[1]))
    }

    pub fn width(&self) -> f64 {
        let b = self.bounds();
        (b[2] - b[0]).max((b[3] - b[1]) * 0.7)
    }

    /// The part of the photo its parts are drawn on.
    pub fn window(&self, places: usize) -> Window {
        let (c, long) = self.middle();
        let half = long * 0.72;
        Window::over([c.0 - half, c.1 - half, c.0 + half, c.1 + half], places, (240.0 / long).max(1.0))
    }

    /// The least there has to be of `part` on `w` to be worth selecting.
    pub fn least(&self, part: Part, w: &Window) -> f64 {
        let long = self.middle().1 / w.scale;
        long * long
            * match part {
                Part::Iris | Part::EyeWhites => 0.0012,
                Part::Teeth => 0.002,
                Part::Eyebrows | Part::Lips | Part::UnderEyes => 0.004,
                Part::Beard => 0.02,
                _ => 0.05,
            }
    }

    /// Its parts on the places of `w`, where the photo has the colours `seen` (0 to 255) and the model that
    /// tells skin from hair is as sure as `skin` that it is a face's.
    pub fn parts(&self, w: &Window, seen: &[[f32; 3]], skin: &Plane) -> Vec<(Part, Plane)> {
        let of = |ix: &[usize]| ix.iter().map(|i| self.at[*i]).collect::<Vec<At>>();
        let line = |ix: &[usize]| drawn(w, &smooth(&of(ix)));
        let grey = Plane { width: w.width, height: w.height, data: seen.iter().map(|c| (c[0] + c[1] + c[2]) / 765.0).collect() };
        let long = self.middle().1 / w.scale;
        let n = grey.data.len();
        let make = |f: &dyn Fn(usize) -> f32| Plane { width: w.width, height: w.height, data: (0..n).map(f).collect() };
        let round = |c: At, r: f64| {
            let p: Vec<At> = (0..48).map(|i| (f64::from(i) / 48.0 * std::f64::consts::TAU).sin_cos()).map(|(s, k)| (c.0 + r * k, c.1 + r * s)).collect();
            drawn(w, &p)
        };

        let eyes = line(&EYES[0]).with(&line(&EYES[1]), f32::max);
        let iris = IRIS.map(|c| {
            let m = self.at[c];
            round(m, (1..5).map(|i| (self.at[c + i].0 - m.0).hypot(self.at[c + i].1 - m.1)).sum::<f64>() / 4.0)
        });
        let iris = iris[0].clone().with(&iris[1], f32::max).with(&eyes, f32::min);
        let whites = eyes.clone().with(&iris, |e, i| (e - i).max(0.0));
        let mouth = line(&MOUTH);
        let lips = line(&LIPS).with(&mouth, |a, b| (a - b).max(0.0));

        // how bright the skin is: in the middle of all of it
        let median = |on: &dyn Fn(usize) -> bool| {
            let mut v: Vec<f32> = (0..n).filter(|i| on(*i)).map(|i| grey.data[i]).collect();
            if v.is_empty() {
                return None;
            }
            let m = v.len() / 2;
            Some(*v.select_nth_unstable_by(m, f32::total_cmp).1)
        };
        // teeth: what is bright and has little colour inside the lips
        let light = median(&|i| skin.data[i] > 0.8 && eyes.data[i] < 0.1).unwrap_or(0.5);
        let (dark, bright) = ((light * 0.55).clamp(0.12, 0.33), (light * 0.8).clamp(0.2, 0.5));
        let teeth = make(&|i| {
            let c = seen[i];
            let colour = c.iter().copied().fold(f32::MIN, f32::max) - c.iter().copied().fold(f32::MAX, f32::min);
            let top = c.iter().copied().fold(1.0, f32::max);
            mouth.data[i] * ramp(dark, bright, grey.data[i]) * ramp(0.52, 0.36, colour / top)
        });

        // eyebrows: what is darker than the skin around where they are
        let brows = line(&BROWS[0]).with(&line(&BROWS[1]), f32::max);
        let grown = brows.blur(long * 0.012).map(|v| if v > 0.12 { 1.0 } else { 0.0 });
        let by_brows = median(&|i| skin.data[i] > 0.8 && brows.data[i] < 0.1 && eyes.data[i] < 0.1).unwrap_or(light);
        let darker = grey.clone().map(|g| ramp(by_brows * 0.86, by_brows * 0.61, g)).blur(1.6).map(|v| (v * 1.7).min(1.0));
        let brows = grown.blur(2.0).with(&darker, f32::min).blur(1.0);

        // under the eyes: from the lower lid down by a third of the eye's width
        let under = EYES.map(|e| {
            let low = of(&e[..9]);
            let wide = low.iter().map(|p| p.0).fold(f64::MIN, f64::max) - low.iter().map(|p| p.0).fold(f64::MAX, f64::min);
            // (down as the face is: from the nose to the chin)
            let (a, b) = (self.at[NOSE], self.at[CHIN]);
            let l = (b.0 - a.0).hypot(b.1 - a.1).max(1e-6);
            let d = ((b.0 - a.0) / l * wide, (b.1 - a.1) / l * wide);
            let shifted = |k: f64| low.iter().map(move |p| (p.0 + d.0 * k, p.1 + d.1 * k)).collect::<Vec<At>>();
            let mut p = shifted(0.05);
            p.extend(shifted(0.36).into_iter().rev());
            drawn(w, &p)
        });
        let under = under[0].clone().with(&under[1], f32::max).blur(long * 0.012).with(&eyes, |u, e| u * (1.0 - e));

        let holes = eyes.clone().with(&line(&LIPS), f32::max).with(&mouth, f32::max).blur(1.2);
        let radius = (w.width / 130).max(2);
        let face = skin.on_edges(&grey, radius, 2e-4).with(&holes, |f, h| f * (1.0 - h));

        let mut out = vec![
            (Part::FaceSkin, face),
            (Part::UnderEyes, under),
            (Part::Eyebrows, brows),
            (Part::Iris, iris),
            (Part::EyeWhites, whites),
            (Part::Lips, lips.clone()),
            (Part::Teeth, teeth),
        ];
        out.extend(self.beard(w, &grey, skin, &lips.with(&mouth, f32::max)).map(|b| (Part::Beard, b)));
        out
    }

    /// A beard: the lower face where it is darker than the cheeks, if it is rough as hair is. A
    /// shadow on a chin is dark too, but smooth.
    fn beard(&self, w: &Window, grey: &Plane, skin: &Plane, mouth: &Plane) -> Option<Plane> {
        let long = self.middle().1 / w.scale;
        let n = grey.data.len();
        let (nose, chin) = (w.place(self.at[NOSE]), w.place(self.at[CHIN]));
        let l = (chin.0 - nose.0).hypot(chin.1 - nose.1).max(1e-6);
        let down = ((chin.0 - nose.0) / l, (chin.1 - nose.1) / l);
        let place = |i: usize| ((i % w.width) as f64, (i / w.width) as f64);
        let cheeks = CHEEKS.map(|c| w.place(self.at[c]));
        let on_cheek = |i: usize| {
            let p = place(i);
            cheeks.iter().any(|c| (p.0 - c.0).hypot(p.1 - c.1) < long * 0.06) && skin.data[i] > 0.5
        };
        // what is finer than a few hundredths of the face, against how bright it is there
        let soft = grey.blur(long * 0.008);
        let rough = grey.clone().with(&soft, |a, b| (a - b).abs() / b.max(0.04)).blur(long * 0.02);
        let mean = |p: &Plane, on: &dyn Fn(usize) -> f32| {
            let s: f32 = (0..n).map(on).sum();
            (s > 20.0).then(|| (0..n).map(|i| p.data[i] * on(i)).sum::<f32>() / s)
        };
        let cheek = |i: usize| if on_cheek(i) { 1.0 } else { 0.0 };
        let (bright, smooth_skin) = (mean(grey, &cheek)?, mean(&rough, &cheek)?);
        let low = |i: usize| {
            let p = place(i);
            let d = (p.0 - nose.0) * down.0 + (p.1 - nose.1) * down.1;
            ramp(0.0, 1.0, (d / (long * 0.03)) as f32) * if skin.data[i] > 0.35 { 1.0 } else { 0.0 } * (1.0 - mouth.data[i])
        };
        let dark = Plane { width: w.width, height: w.height, data: (0..n).map(|i| low(i) * ramp(bright * 0.9, bright * 0.66, soft.data[i])).collect() };
        let sure = mean(&rough, &|i| if dark.data[i] > 0.5 { 1.0 } else { 0.0 })?;
        let much = dark.sum() / (0..n).map(low).sum::<f32>().max(1.0);
        if sure < smooth_skin.max(LEAST_ROUGH) * 3.0 || much < 0.5 {
            return None;
        }
        let out = dark.blur(long * 0.01).with(mouth, |v, m| (v * 1.2).min(1.0) * (1.0 - m));
        Some(out)
    }
}
