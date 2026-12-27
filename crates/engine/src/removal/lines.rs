//! Power lines: long, thin, darker or brighter than what is on both sides, and hardly bent.
//! A model outside the engine says what is where. The sky is searched first, for faint lines too; then
//! mountains, trees and fields, where a wire is told from a furrow or a mown edge by how thin and hard it
//! is; last the houses, whose own lines look like wires: those are only offered. A line that runs on in front
//! of something else is followed there, as a piece of its own. What hangs on a wire in the sky goes with it.

use lightcraft_geom::Point;
use lightcraft_pipeline::geometry::Frame;
use rayon::prelude::*;

use super::found::{Area, Fill, Picture};
use super::hanging::hanging;
use super::people::{Found, Stays};
use super::{median, wider};

/// A line found: along `points` (0 to 1 of the photo without its lens corrections).
#[derive(Clone, Debug, PartialEq)]
pub struct Line {
    pub points: Vec<Point>,
    /// How thick, as a part of the photo's long edge.
    pub thick: f64,
    /// In front of something other than the sky.
    pub covering: bool,
    /// It may be something else, so it is only offered.
    pub doubtful: bool,
    /// Places of what hangs on it and goes with it ([`super::hanging`]).
    pub beside: Vec<Point>,
}

/// What a place of the photo shows, for telling a wire from other lines.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ground {
    /// Houses, streets and everything else that has lines of its own.
    Built,
    /// Mountains, trees: no straight lines.
    Far,
    /// Grass, fields, earth: furrows, paths and mown edges.
    Near,
    /// Water, people, vehicles: never searched.
    Never,
}

impl Ground {
    /// From the app's number for it.
    pub fn of(v: u8) -> Ground {
        match v {
            1 => Ground::Far,
            2 => Ground::Near,
            3 => Ground::Never,
            _ => Ground::Built,
        }
    }
}

/// Which part of the photo a search is in.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Part {
    Sky,
    Land,
    Houses,
}

impl Part {
    /// How far a line has to stand out there, and how much of it has to.
    fn needs(self) -> (f32, f32) {
        match self {
            Part::Sky => (STRENGTH, AGREE),
            Part::Land => (4.0, 0.8),
            Part::Houses => (9.0, 0.9),
        }
    }
}

/// Long edge of the picture searched: finer lines don't show there, but coarser ones cost more.
const EDGE: f32 = 1200.0;
/// How far a line has to stand out, in levels of 255: on the average over a stretch of it.
const STRENGTH: f32 = 2.4;
/// How much of the stretch has to be darker (or brighter) than both sides.
const AGREE: f32 = 0.72;
/// Half the stretch a place is judged on.
const HALF: i32 = 36;
const DIRECTIONS: usize = 36;
/// Steeper than this is a mast, a pole, the edge of a tower.
const STEEP: f32 = 72.0;
/// Shorter lines (as a part of the long edge) aren't listed, unless they stand out clearly.
const SHORT: f32 = 0.1;
const SHORT_CLEAR: f32 = 0.06;
const MOST: usize = 30;

struct Search<'a> {
    grey: &'a [f32],
    w: usize,
    h: usize,
    /// Pixels of the picture for each of one with [`EDGE`].
    u: f32,
}

type Place = (f32, f32);

impl Search<'_> {
    fn at(&self, (x, y): Place) -> f32 {
        let (x, y) = (x.clamp(0.0, (self.w - 1) as f32), y.clamp(0.0, (self.h - 1) as f32));
        let (x0, y0) = (x as usize, y as usize);
        let (x1, y1) = ((x0 + 1).min(self.w - 1), (y0 + 1).min(self.h - 1));
        let (tx, ty) = (x - x0 as f32, y - y0 as f32);
        let g = |x: usize, y: usize| self.grey[y * self.w + x];
        (g(x0, y0) * (1.0 - tx) + g(x1, y0) * tx) * (1.0 - ty) + (g(x0, y1) * (1.0 - tx) + g(x1, y1) * tx) * ty
    }

    fn holds(&self, (x, y): Place) -> bool {
        x >= 0.0 && y >= 0.0 && x < self.w as f32 && y < self.h as f32
    }

    /// How `p` differs from both sides of a line through it in direction `n` across: the smaller difference, 0 when they disagree.
    fn stands_out(&self, p: Place, n: Place) -> f32 {
        let g = self.at(p);
        [3.0, 6.0].into_iter().fold(0.0f32, |best, d| {
            let d = d * self.u;
            let (a, b) = (g - self.at((p.0 + n.0 * d, p.1 + n.1 * d)), g - self.at((p.0 - n.0 * d, p.1 - n.1 * d)));
            let v = if a * b > 0.0 { a.abs().min(b.abs()).min(30.0).copysign(a) } else { 0.0 };
            if v.abs() > best.abs() { v } else { best }
        })
    }

    /// The mean of [`Self::stands_out`] over a stretch through `p`, and how much of it agrees.
    fn stretch(&self, p: Place, angle: f32, half: f32) -> (f32, f32) {
        let (s, c) = angle.sin_cos();
        let (mut sum, mut signs, mut n) = (0.0f32, 0.0f32, 0.0f32);
        let mut t = -half;
        while t <= half {
            let q = (p.0 + c * t * self.u, p.1 + s * t * self.u);
            if self.holds(q) {
                let v = self.stands_out(q, (-s, c));
                sum += v;
                signs += if v.abs() > 0.4 { v.signum() } else { 0.0 };
                n += 1.0;
            }
            t += 3.0;
        }
        if n < 4.0 { (0.0, 0.0) } else { (sum / n, (signs / n).abs()) }
    }

    /// The strongest line through each place of `sky`: how strong, and its direction.
    fn everywhere(&self, sky: &[bool], agree: f32) -> Vec<(f32, f32)> {
        let (w, h) = (self.w as i32, self.h as i32);
        let turns: Vec<f32> = (0..DIRECTIONS).map(|q| (q as f32 / DIRECTIONS as f32 - 0.5) * 180.0).filter(|a| a.abs() <= STEEP).map(f32::to_radians).collect();
        let one = |angle: &f32| -> Vec<f32> {
            let (s, c) = angle.sin_cos();
            let mut diff = vec![0i8; self.grey.len()];
            for d in [3.0f32, 6.0] {
                let (dx, dy) = ((-s * d * self.u).round() as i32, (c * d * self.u).round() as i32);
                diff.par_chunks_mut(self.w).enumerate().for_each(|(y, row)| {
                    let y = y as i32;
                    if y + dy < 0 || y + dy >= h || y - dy < 0 || y - dy >= h {
                        return;
                    }
                    for (x, out) in row.iter_mut().enumerate() {
                        let x = x as i32;
                        if x + dx < 0 || x + dx >= w || x - dx < 0 || x - dx >= w {
                            continue;
                        }
                        let (i, a, b) = ((y * w + x) as usize, ((y + dy) * w + x + dx) as usize, ((y - dy) * w + x - dx) as usize);
                        if sky[i] && sky[a] && sky[b] {
                            let (p, q) = (self.grey[i] - self.grey[a], self.grey[i] - self.grey[b]);
                            let v = if p * q > 0.0 { p.abs().min(q.abs()).min(30.0).copysign(p) } else { 0.0 };
                            // (in quarters of a level)
                            let v = (v * 4.0) as i8;
                            if v.unsigned_abs() > out.unsigned_abs() {
                                *out = v;
                            }
                        }
                    }
                });
            }
            let steps: Vec<(i32, i32)> =
                (-HALF..=HALF).step_by(3).map(|t| ((c * t as f32 * self.u).round() as i32, (s * t as f32 * self.u).round() as i32)).collect();
            let mut out = vec![0.0f32; self.grey.len()];
            out.par_chunks_mut(self.w).enumerate().for_each(|(y, row)| {
                for (x, out) in row.iter_mut().enumerate().filter(|(x, _)| diff[y * self.w + x] != 0) {
                    let (mut sum, mut signs, mut n) = (0i32, 0i32, 0i32);
                    for (dx, dy) in &steps {
                        let (px, py) = (x as i32 + dx, y as i32 + dy);
                        if px >= 0 && py >= 0 && px < w && py < h {
                            let v = i32::from(diff[(py * w + px) as usize]);
                            sum += v;
                            signs += if v.abs() > 1 { v.signum() } else { 0 };
                            n += 1;
                        }
                    }
                    if n > steps.len() as i32 / 2 && signs.abs() as f32 >= agree * n as f32 {
                        *out = sum as f32 / (4 * n) as f32;
                    }
                }
            });
            out
        };
        let mut best = vec![(0.0f32, 0.0f32); self.grey.len()];
        for a in &turns {
            let v = one(a);
            best.par_iter_mut().zip(&v).for_each(|(b, v)| {
                if v.abs() > b.0.abs() {
                    *b = (*v, *a);
                }
            });
        }
        best
    }

    /// From `p` along `angle`, as long as there is a line and `inside` holds: the places it passes,
    /// and the direction it ends in. `sign`: whether it is brighter or darker; `gap`: how much of it may be missing.
    fn follow(&self, p: Place, mut angle: f32, sign: f32, gap: f32, strength: f32, inside: &dyn Fn(Place) -> bool) -> (Vec<Place>, f32, f32) {
        let (mut p, start, step) = (p, angle, 4.0);
        let (mut out, mut sure, mut turn): (Vec<Place>, usize, f32) = (Vec::new(), 0, angle);
        let mut missing = 0.0;
        while out.len() < 3000 {
            let (s, c) = angle.sin_cos();
            let ahead = (p.0 + c * step * self.u, p.1 + s * step * self.u);
            if !self.holds(ahead) || !inside(ahead) {
                break;
            }
            let mut best = (0.0f32, 0.0f32, 0.0f32, 0.0f32);
            for o in [0.0f32, -0.6, 0.6, -1.2, 1.2] {
                for t in [0.0f32, -1.5, 1.5] {
                    let (q, a) = ((ahead.0 - s * o * self.u, ahead.1 + c * o * self.u), angle + t.to_radians());
                    let (v, agree) = self.stretch(q, a, 15.0);
                    let v = v * sign - 0.25 * o.abs() - 0.1 * t.abs();
                    if v > best.0 {
                        best = (v, agree, o, t);
                    }
                }
            }
            if best.0 >= strength && best.1 >= 0.55 {
                angle += best.3.to_radians();
                p = (ahead.0 - s * best.2 * self.u, ahead.1 + c * best.2 * self.u);
                missing = 0.0;
                out.push(p);
                (sure, turn) = (out.len(), angle);
            } else {
                missing += step;
                p = ahead;
                out.push(p);
                if missing > gap {
                    break;
                }
            }
            // (a wire sags, but it doesn't go round a bend)
            if (angle - start).abs() > 0.6 {
                break;
            }
        }
        out.truncate(sure);
        let share = if out.is_empty() { 0.0 } else { sure as f32 / out.len() as f32 };
        (out, turn, share)
    }

    /// How much of the line along `way` (0 to 1) has nothing but sky on both sides, or lines that
    /// run along with it: the bars of a tower have others across them, a twig has twigs.
    fn alone(&self, way: &[Place]) -> f32 {
        const BESIDE: [f32; 8] = [8.0, 12.0, 17.0, 23.0, -8.0, -12.0, -17.0, -23.0];
        let step = (way.len() / 60).max(1);
        let all: Vec<[f32; 8]> = way
            .windows(2)
            .step_by(step)
            .map(|p| {
                let (dx, dy) = (p[1].0 - p[0].0, p[1].1 - p[0].1);
                let l = dx.hypot(dy).max(1e-3);
                BESIDE.map(|o| self.at((p[0].0 - dy / l * o * self.u, p[0].1 + dx / l * o * self.u)))
            })
            .collect();
        let even = |i: usize| {
            let v = &all[i];
            let (lo, hi) = v.iter().fold((f32::MAX, f32::MIN), |r, v| (r.0.min(*v), r.1.max(*v)));
            let steady = |o: usize| {
                let mut near: Vec<f32> = all[i.saturating_sub(6)..(i + 7).min(all.len())].iter().map(|v| v[o]).collect();
                median(&mut near).is_some_and(|m| (v[o] - m).abs() < 17.0)
            };
            hi - lo < 34.0 || (all.len() > 12 && (0..8).filter(|o| !steady(*o)).count() <= 1)
        };
        (0..all.len()).filter(|i| even(*i)).count() as f32 / all.len().max(1) as f32
    }

    /// How far the line along `way` stands out from close beside it, on the average.
    fn contrast(&self, way: &[Place]) -> f32 {
        let all = way.windows(2).map(|p| {
            let (dx, dy) = (p[1].0 - p[0].0, p[1].1 - p[0].1);
            let l = dx.hypot(dy).max(1e-3);
            self.stands_out(p[0], (-dy / l, dx / l))
        });
        (all.sum::<f32>() / (way.len() as f32 - 1.0).max(1.0)).abs()
    }

    /// How even the line along `way` is: its mean over how much it changes.
    fn even(&self, way: &[Place]) -> f32 {
        let v: Vec<f32> = way
            .windows(2)
            .map(|p| {
                let (dx, dy) = (p[1].0 - p[0].0, p[1].1 - p[0].1);
                let l = dx.hypot(dy).max(1e-3);
                self.stands_out(p[0], (-dy / l, dx / l))
            })
            .collect();
        let n = v.len().max(1) as f32;
        let mean = v.iter().sum::<f32>() / n;
        mean.abs() / (v.iter().map(|v| (v - mean).powi(2)).sum::<f32>() / n).sqrt().max(0.1)
    }

    /// How far the line at `p` reaches to both sides of it (`n`: across it), to where it is half as strong; `None`: it hardly shows there.
    fn sides(&self, p: Place, n: Place) -> Option<(f32, f32)> {
        let g = |o: f32| self.at((p.0 + n.0 * o, p.1 + n.1 * o));
        let out = 11.0 * self.u;
        let far = (g(out) + g(-out) + g(out * 0.8) + g(-out * 0.8)) / 4.0;
        // (from its strongest place on)
        let top = (-8..=8).map(|i| i as f32 * 0.25 * self.u).max_by(|a, b| (g(*a) - far).abs().total_cmp(&(g(*b) - far).abs()))?;
        let deep = g(top) - far;
        if deep.abs() < 1.0 {
            return None;
        }
        let side = |way: f32| {
            let mut o = 0.0;
            while o < out && (g(top + way * o) - far) / deep > 0.5 {
                o += 0.25;
            }
            o
        };
        Some((top + side(1.0), side(-1.0) - top))
    }

    /// Put `way` on the middle of its line; how thick the line is, in pixels.
    fn centre(&self, way: &mut [Place]) -> f32 {
        let across = |i: usize| {
            let (a, b) = (way[i.saturating_sub(2)], way[(i + 2).min(way.len() - 1)]);
            let (dx, dy) = (b.0 - a.0, b.1 - a.1);
            let l = dx.hypot(dy).max(1e-3);
            (-dy / l, dx / l)
        };
        let n: Vec<Place> = (0..way.len()).map(across).collect();
        let sides: Vec<Option<(f32, f32)>> = way.iter().zip(&n).map(|(p, n)| self.sides(*p, *n)).collect();
        for (i, p) in way.iter_mut().enumerate() {
            let mut near: Vec<f32> = sides[i.saturating_sub(5)..(i + 6).min(n.len())].iter().flatten().map(|s| (s.0 - s.1) / 2.0).collect();
            let off = median(&mut near).unwrap_or(0.0).clamp(-3.0 * self.u, 3.0 * self.u);
            *p = (p.0 + n[i].0 * off, p.1 + n[i].1 * off);
        }
        median(&mut sides.iter().flatten().map(|s| s.0 + s.1).collect::<Vec<_>>()).unwrap_or(1.0)
    }
}

/// How far `way` is from the smooth curve a wire hangs in, in pixels.
fn wobble(way: &[Place]) -> f32 {
    let (Some(a), Some(b)) = (way.first(), way.last()) else { return 0.0 };
    let (dx, dy) = (b.0 - a.0, b.1 - a.1);
    let l = dx.hypot(dy).max(1.0);
    // along the straight way between its ends (−0.5 to 0.5), and off it; then the parabola nearest to that
    let at = |p: &Place| {
        let (x, y) = (p.0 - a.0, p.1 - a.1);
        (f64::from((x * dx + y * dy) / (l * l)) - 0.5, f64::from((y * dx - x * dy) / l))
    };
    let mut m = [[0.0f64; 4]; 3];
    for (t, v) in way.iter().map(at) {
        let q = [1.0, t, t * t, v];
        for (i, row) in m.iter_mut().enumerate() {
            row.iter_mut().zip(q).for_each(|(m, w)| *m += q[i] * w);
        }
    }
    for i in 0..3 {
        let d = m[i][i];
        if d.abs() < 1e-9 {
            return 0.0;
        }
        m[i].iter_mut().for_each(|v| *v /= d);
        let row = m[i];
        for (_, other) in m.iter_mut().enumerate().filter(|(k, _)| *k != i) {
            let f = other[i];
            other.iter_mut().zip(row).for_each(|(o, r)| *o -= f * r);
        }
    }
    let off: f64 = way.iter().map(at).map(|(t, v)| (v - m[0][3] - m[1][3] * t - m[2][3] * t * t).powi(2)).sum();
    (off / way.len() as f64).sqrt() as f32
}

fn long(way: &[Place]) -> f32 {
    way.windows(2).map(|p| (p[1].0 - p[0].0).hypot(p[1].1 - p[0].1)).sum()
}

/// The search as it goes on through the parts of a photo.
struct Hunt<'a> {
    s: Search<'a>,
    /// Places of lines already looked at.
    seen: Vec<bool>,
    ways: Vec<Vec<Place>>,
    out: Vec<(f32, Line)>,
}

/// The power lines in photo `p`; `sky`: how sure a model is, on `side` × `side` places over the
/// whole photo, that there is sky (above 0: it is); `ground`: what is there otherwise (empty: not known, only the sky is searched).
pub fn lines(p: &Picture, sky: &[f32], ground: &[Ground], side: usize) -> Vec<Line> {
    let (w, h) = (p.width, p.height);
    if side == 0 || sky.len() != side * side || w < 64 || h < 64 {
        return Vec::new();
    }
    let grey = p.grey();
    let u = w.max(h) as f32 / EDGE;
    let place = |i: usize| (((i % w) as f32 + 0.5) / w as f32 * side as f32 - 0.5, ((i / w) as f32 + 0.5) / h as f32 * side as f32 - 0.5);
    let is: Vec<bool> = (0..w * h)
        .into_par_iter()
        .map(|i| {
            let (x, y) = place(i);
            let (x, y) = (x.clamp(0.0, (side - 1) as f32), y.clamp(0.0, (side - 1) as f32));
            let (x0, y0) = (x as usize, y as usize);
            let (x1, y1, tx, ty) = ((x0 + 1).min(side - 1), (y0 + 1).min(side - 1), x - x0 as f32, y - y0 as f32);
            let g = |x: usize, y: usize| sky[y * side + x];
            (g(x0, y0) * (1.0 - tx) + g(x1, y0) * tx) * (1.0 - ty) + (g(x0, y1) * (1.0 - tx) + g(x1, y1) * tx) * ty > 0.0
        })
        .collect();
    let enough = |v: &[bool]| v.iter().filter(|s| **s).count() * 200 >= w * h;
    let not = |v: &[bool]| -> Vec<bool> { v.iter().map(|v| !v).collect() };
    // a wire is a gap in what the model finds: closed; and a little away from its edge
    let closed = |v: &[bool]| not(&wider(&not(&wider(v, w, h, 7.0 * u)), w, h, 7.0 * u));
    let inner = |v: &[bool]| not(&wider(&not(v), w, h, 4.0 * u));
    let mut f = Hunt { s: Search { grey: &grey, w, h, u }, seen: vec![false; w * h], ways: Vec::new(), out: Vec::new() };
    if enough(&is) {
        let all = closed(&is);
        f.search(Part::Sky, &all, &inner(&all), &[]);
        f.leave_lamps(&all);
    }
    if ground.len() == side * side {
        let around: Vec<Ground> = (0..w * h)
            .into_par_iter()
            .map(|i| {
                let (x, y) = place(i);
                ground[(y.round().max(0.0) as usize).min(side - 1) * side + (x.round().max(0.0) as usize).min(side - 1)]
            })
            .collect();
        let land: Vec<bool> = is.iter().zip(&around).map(|(s, g)| *s || matches!(g, Ground::Far | Ground::Near)).collect();
        if enough(&land) {
            let all = closed(&land);
            f.search(Part::Land, &all, &inner(&all), &around);
        }
        let any: Vec<bool> = is.iter().zip(&around).map(|(s, g)| *s || *g != Ground::Never).collect();
        if enough(&any) {
            let before = f.out.len();
            f.search(Part::Houses, &any, &inner(&any), &around);
            // along the edge of the sky or the land there are roofs, not wires
            let edge = wider(&closed(&land), w, h, 9.0 * u);
            let deep = not(&wider(&not(&land), w, h, 9.0 * u));
            f.leave_walls(before, |p| f_at(&edge, w, h, p) && !f_at(&deep, w, h, p));
        }
    }
    f.out.sort_by(|a, b| a.1.doubtful.cmp(&b.1.doubtful).then(b.0.total_cmp(&a.0)));
    f.out.truncate(MOST);
    let mut out: Vec<Line> = f.out.into_iter().map(|(_, l)| l).collect();
    if out.iter().any(|l| !l.covering && !l.doubtful) {
        let sky = closed(&is);
        let own: Vec<usize> = (0..out.len()).filter(|i| !out[*i].covering && !out[*i].doubtful).collect();
        let ways: Vec<(Vec<Place>, f32)> = own
            .iter()
            .map(|i| (out[*i].points.iter().map(|p| ((p.x * w as f64) as f32, (p.y * h as f64) as f32)).collect(), out[*i].thick as f32 * w.max(h) as f32))
            .collect();
        for (i, places) in own.into_iter().zip(hanging(&grey, &sky, w, h, u, &ways)) {
            out[i].beside = places.into_iter().map(|p| Point::new(((p % w) as f64 + 0.5) / w as f64, ((p / w) as f64 + 0.5) / h as f64)).collect();
        }
    }
    out
}

impl Hunt<'_> {
    fn on(&self, v: &[bool], (x, y): Place) -> bool {
        self.s.holds((x, y)) && v[y as usize * self.s.w + x as usize]
    }

    /// A short line that ends at something small that is alone in the `sky` is the arm of a lamp or a sign: only offered.
    fn leave_lamps(&mut self, sky: &[bool]) {
        let (w, h, u) = (self.s.w, self.s.h, self.s.u);
        let most = w * h / 250;
        let mut small = |start: usize| {
            let (mut seen, mut todo) = (std::collections::HashSet::from([start]), vec![start]);
            while let Some(i) = todo.pop() {
                let (x, y) = (i % w, i / w);
                // (it goes on beyond the photo, or is large)
                if x == 0 || y == 0 || x + 1 == w || y + 1 == h || seen.len() > most {
                    return false;
                }
                todo.extend([i - 1, i + 1, i - w, i + w].into_iter().filter(|j| !sky[*j] && seen.insert(*j)));
            }
            true
        };
        for (long, l) in &mut self.out {
            if *long > 0.25 * w.max(h) as f32 {
                continue;
            }
            let place = |p: &Point| (p.x * w as f64, p.y * h as f64);
            let ends = [(&l.points[l.points.len().min(6) - 1], &l.points[0]), (&l.points[l.points.len().saturating_sub(6)], &l.points[l.points.len() - 1])];
            l.doubtful |= ends.into_iter().any(|(from, to)| {
                let ((ax, ay), (bx, by)) = (place(from), place(to));
                let d = (bx - ax).hypot(by - ay).max(1e-6);
                let next = (0..=(10.0 * u) as usize).map(|t| (bx + (bx - ax) / d * t as f64, by + (by - ay) / d * t as f64));
                let hit = next.filter(|p| p.0 >= 0.0 && p.1 >= 0.0 && p.0 < w as f64 && p.1 < h as f64).map(|p| p.1 as usize * w + p.0 as usize).find(|i| !sky[*i]);
                hit.is_some_and(&mut small)
            });
        }
    }

    /// Of the lines from `from` on, found on houses, leave those out that lie side by side with others
    /// (boards, cladding, shutters, steps) or along `eaves`.
    fn leave_walls(&mut self, from: usize, eaves: impl Fn(&Point) -> bool) {
        let (w, h, u) = (self.s.w as f64, self.s.h as f64, f64::from(self.s.u));
        let ends = |l: &Line| {
            let (a, b) = (l.points[0], l.points[l.points.len() - 1]);
            ((a.x * w, a.y * h), (b.x * w, b.y * h))
        };
        let new = self.out.split_off(from);
        let beside = |a: &Line, b: &Line| {
            let ((ax, ay), (bx, by)) = ends(a);
            let (dx, dy) = (bx - ax, by - ay);
            let l = dx.hypot(dy).max(1.0);
            let ((cx, cy), (ex, ey)) = ends(b);
            let off = |x: f64, y: f64| ((y - ay) * dx - (x - ax) * dy) / l;
            let along = |x: f64, y: f64| ((x - ax) * dx + (y - ay) * dy) / l;
            let (c, e) = (off(cx, cy), off(ex, ey));
            let (p, q) = (along(cx, cy).min(along(ex, ey)), along(cx, cy).max(along(ex, ey)));
            (c - e).abs() < 0.05 * l.max(q - p) && (c + e).abs() / 2.0 < 90.0 * u && p < l && q > 0.0
        };
        let own: Vec<&Line> = new.iter().map(|(_, l)| l).collect();
        let keep: Vec<bool> = own
            .iter()
            .enumerate()
            .map(|(i, l)| {
                let many = own.iter().enumerate().filter(|(j, o)| *j != i && beside(l, o)).count() >= 2;
                let roof = l.points.iter().filter(|p| eaves(p)).count() * 2 > l.points.len();
                !many && !roof
            })
            .collect();
        let mut kept: Vec<(f32, Line)> = new.into_iter().zip(keep).filter(|(_, k)| *k).map(|(l, _)| l).collect();
        kept.sort_by(|a, b| b.0.total_cmp(&a.0));
        kept.truncate(8);
        self.out.append(&mut kept);
    }

    /// Whether a line found outside the sky is a wire (`Some(true)`: it may be): a furrow, a path or a
    /// mown edge is soft, changes along its way or isn't smooth.
    fn wire(&self, part: Part, way: &[Place], contrast: f32, sharp: f32, alone: f32, around: &[Ground]) -> Option<bool> {
        let s = &self.s;
        let (even, wobble) = (s.even(way), wobble(way) / s.u);
        if even < 0.7 || wobble > 1.6 || long(way) < SHORT * s.w.max(s.h) as f32 {
            return None;
        }
        // (a thick cable near the camera)
        let cable = contrast > 24.0 && sharp > 4.0 && even > 2.5;
        let near = way.iter().filter(|p| s.holds(**p) && around[p.1 as usize * s.w + p.0 as usize] == Ground::Near).count() * 2 > way.len();
        match part {
            Part::Sky => Some(false),
            Part::Land if near => (alone >= 0.5 && (sharp > 9.0 && even > 1.4 || cable)).then_some(wobble > 1.1),
            // (rough woods are never even beside a wire: there it has to be longer and clearer)
            Part::Land => {
                let through = sharp > 8.0 && even > 1.5 && long(way) > 0.2 * s.w.max(s.h) as f32;
                (alone >= 0.5 && (sharp > 5.0 || cable) || through).then_some(false)
            }
            Part::Houses => (sharp > 7.0 && even > 1.2 && wobble < 1.2 && long(way) > 0.14 * s.w.max(s.h) as f32).then_some(true),
        }
    }

    /// A wire that leaves the sky (`closed`) at `p` in the direction `turn`, found again where the sky goes on
    /// behind a spire, a mast or an arch; its first place is the one nearest to `p`.
    fn leap(&self, p: Place, turn: f32, sign: f32, closed: &[bool]) -> Option<Vec<Place>> {
        let (s, u) = (&self.s, self.s.u);
        let long_edge = s.w.max(s.h) as f32;
        let sky = |q: Place| self.on(closed, q);
        let (sin, cos) = turn.sin_cos();
        let mut d = 8.0 * u;
        while d < 0.1 * long_edge {
            let q = (p.0 + cos * d, p.1 + sin * d);
            d += 4.0 * u;
            // (all of the stretch it is judged on is sky)
            if ![-12.0, -6.0, 0.0, 6.0, 12.0].iter().all(|t| sky((q.0 + cos * t * u, q.1 + sin * t * u))) {
                continue;
            }
            let far = 3.0 * u + 0.05 * d;
            let mut best = (0.0f32, q, turn);
            for i in -10..=10 {
                let off = far * i as f32 / 10.0;
                let at = (q.0 - sin * off, q.1 + cos * off);
                for k in -3..=3 {
                    let angle = turn + 0.03 * k as f32;
                    let (v, agree) = s.stretch(at, angle, 12.0);
                    if v * sign > best.0 && agree > 0.9 {
                        best = (v * sign, at, angle);
                    }
                }
            }
            if best.0 < 3.0 {
                continue;
            }
            let (_, at, angle) = best;
            let (ahead, _, _) = s.follow(at, angle, sign, 14.0, 2.0, &sky);
            let (back, _, _) = s.follow(at, angle + std::f32::consts::PI, sign, 14.0, 2.0, &sky);
            let mut way: Vec<Place> = back.into_iter().rev().chain([at]).chain(ahead).collect();
            if long(&way) < 0.02 * long_edge || wobble(&way) > 1.6 * u {
                return None;
            }
            s.centre(&mut way);
            // up to where that sky ends
            for (end, (dx, dy)) in [(0, (-cos, -sin)), (way.len() - 1, (cos, sin))] {
                let more: Vec<Place> = (1..30).map(|t| (way[end].0 + dx * t as f32 * u, way[end].1 + dy * t as f32 * u)).take_while(|q| sky(*q)).collect();
                if more.len() < 29 {
                    if end == 0 {
                        way.splice(0..0, more.into_iter().rev());
                    } else {
                        way.extend(more);
                    }
                }
            }
            return Some(way);
        }
        None
    }

    /// The lines in the part `inner` of the photo; `closed`: the same up to its edge.
    fn search(&mut self, part: Part, closed: &[bool], inner: &[bool], around: &[Ground]) {
        let (w, h, u) = (self.s.w, self.s.h, self.s.u);
        let (strength, agree) = part.needs();
        let found = self.s.everywhere(inner, agree);
        let mut seeds: Vec<usize> = (0..w * h).filter(|i| found[*i].0.abs() >= strength).collect();
        seeds.sort_unstable_by(|a, b| found[*b].0.abs().total_cmp(&found[*a].0.abs()));
        let norm = |way: &[Place]| way.iter().map(|p| Point::new(f64::from(p.0) / w as f64, f64::from(p.1) / h as f64)).collect::<Vec<_>>();
        let long_edge = w.max(h) as f32;
        for i in seeds {
            if self.seen[i] {
                continue;
            }
            let s = &self.s;
            let ((v, angle), start) = (found[i], ((i % w) as f32 + 0.5, (i / w) as f32 + 0.5));
            let inside = |p: Place| self.on(inner, p);
            let (ahead, a, _) = s.follow(start, angle, v.signum(), 36.0, strength * 0.7, &inside);
            let (back, b, _) = s.follow(start, angle + std::f32::consts::PI, v.signum(), 36.0, strength * 0.7, &inside);
            let mut way: Vec<Place> = back.iter().rev().copied().chain([start]).chain(ahead).collect();
            let contrast = s.contrast(&way);
            let thick = s.centre(&mut way);
            // seen: this line and the light seam beside it, but not one that crosses it
            for p in &way {
                let r = (7.0 * u + thick).ceil() as i32;
                for y in (p.1 as i32 - r).max(0)..(p.1 as i32 + r + 1).min(h as i32) {
                    for x in (p.0 as i32 - r).max(0)..(p.0 as i32 + r + 1).min(w as i32) {
                        let j = y as usize * w + x as usize;
                        let off = (found[j].1 - angle).abs();
                        self.seen[j] |= off.min(std::f32::consts::PI - off) < 0.35;
                    }
                }
            }
            self.seen[i] = true;
            // a streak of cloud is wide and soft
            let sharp = contrast * u / thick.max(u);
            let clear = contrast > 9.0 && sharp > 2.0;
            let alone = s.alone(&way);
            if long(&way) < if clear { SHORT_CLEAR } else { SHORT } * long_edge || thick > 10.0 * u || sharp < 0.64 || (part == Part::Sky && alone < 0.5) {
                continue;
            }
            let doubtful = if part == Part::Sky {
                false
            } else if let Some(d) = self.wire(part, &way, contrast, sharp, alone, around) {
                d
            } else {
                continue;
            };
            // (the same one again, from a place beside it)
            let beside = |p: &Place| self.ways.iter().any(|w: &Vec<Place>| w.iter().any(|q| (q.0 - p.0).hypot(q.1 - p.1) < 5.0 * u));
            if way.iter().filter(|p| beside(p)).count() * 2 > way.len() {
                continue;
            }
            // on to where the sky (the land) ends, or the photo, and further in front of what is there
            let mut covering = Vec::new();
            let mut again = Vec::new();
            let mut loose = 0;
            for (end, turn) in [(false, a), (true, b)] {
                let (sin, cos) = turn.sin_cos();
                let mut p = if end { way[0] } else { way[way.len() - 1] };
                let mut more = Vec::new();
                let mut left = 0.0;
                loop {
                    p = (p.0 + cos * u, p.1 + sin * u);
                    left += 1.0;
                    if !s.holds(p) || !self.on(closed, p) {
                        break;
                    }
                    more.push(p);
                    if left > 60.0 {
                        more.clear();
                        break;
                    }
                }
                if left > 60.0 {
                    loose += 1;
                    continue;
                }
                if !s.holds(p) {
                    more.push(p);
                } else {
                    let (on_it, _, _) = s.follow(p, turn, v.signum(), 14.0, 4.0, &|p| !self.on(inner, p));
                    if long(&on_it) > 0.05 * long_edge {
                        let mut on_it = [vec![p], on_it].concat();
                        s.centre(&mut on_it);
                        // (from a little before the sky's end on, so that no stump stays between the two)
                        let before = more.iter().rev().chain(if end { &way[..] } else { &[] }).copied();
                        let after = way.iter().rev().filter(|_| !end).copied();
                        let near: Vec<Place> = before.chain(after).take_while(|q| (q.0 - p.0).hypot(q.1 - p.1) < 22.0 * u).collect();
                        on_it.splice(0..0, near.into_iter().rev());
                        covering.push(on_it);
                    } else if part == Part::Sky && let Some(there) = self.leap(p, turn, v.signum(), closed) {
                        // (and what it passes in front of on the way there)
                        covering.push(vec![p, there[0]]);
                        again.push(there);
                    }
                }
                if end {
                    way.splice(0..0, more.into_iter().rev());
                } else {
                    way.extend(more);
                }
            }
            if part == Part::Sky {
                let goes_on = covering.iter().map(|c| long(c)).fold(0.0, f32::max) > 0.1 * long_edge;
                if alone < if goes_on || long(&way) > 0.3 * long_edge { 0.65 } else { 0.8 } {
                    continue;
                }
                // a wire comes from somewhere and goes somewhere; a branch or a streak ends in the sky
                if loose > 0 && long(&way) < 0.3 * long_edge {
                    continue;
                }
            }
            let share = f64::from(thick.max(1.0) / long_edge);
            self.out.push((long(&way), Line { points: norm(&way), thick: share, covering: part != Part::Sky, doubtful, beside: Vec::new() }));
            let there = again.iter().map(|c| (long(c), Line { points: norm(c), thick: share, covering: false, doubtful, beside: Vec::new() }));
            let leapt: Vec<Place> = again.iter().map(|c| c[0]).collect();
            self.out.extend(there);
            let sure = |c: &[Place]| !doubtful && leapt.contains(&c[c.len() - 1]) || !doubtful && self.s.contrast(c) * u / thick.max(u) > 3.0 && self.s.even(c) > 0.7;
            let more: Vec<(f32, Line)> = covering.iter().map(|c| (long(c), Line { points: norm(c), thick: share, covering: true, doubtful: !sure(c), beside: Vec::new() })).collect();
            self.out.extend(more);
            self.ways.push(way);
            self.ways.append(&mut covering);
            self.ways.append(&mut again);
            if self.out.len() >= 3 * MOST {
                break;
            }
        }
    }
}

fn f_at(v: &[bool], w: usize, h: usize, p: &Point) -> bool {
    v[((p.y * h as f64).max(0.0) as usize).min(h - 1) * w + ((p.x * w as f64).max(0.0) as usize).min(w - 1)]
}

/// `lines` as the editor shows the photo, on `width` × `height` places, with their soft edges.
pub fn shown(lines: Vec<Line>, frame: &Frame, width: usize, height: usize) -> Vec<Found> {
    let frame = frame.for_mask(true);
    let (w, h) = (width as f64, height as f64);
    let long = w.max(h);
    lines
        .into_iter()
        .filter_map(|l| {
            let way: Vec<(f64, f64)> = l.points.iter().map(|p| frame.mask_to_norm(*p)).map(|p| (p.x * w, p.y * h)).collect();
            // (what a model fills shows the rest of a wire that isn't covered, and goes on with it)
            let half = (if l.covering { l.thick * 0.8 + 0.0022 } else { l.thick * 0.75 + 0.0017 } * long).max(1.6);
            let mut on = std::collections::HashSet::new();
            let mut b = [usize::MAX, usize::MAX, 0, 0];
            for s in way.windows(2) {
                let ((x0, y0), (x1, y1)) = (s[0], s[1]);
                let (dx, dy) = (x1 - x0, y1 - y0);
                let l2 = (dx * dx + dy * dy).max(1e-9);
                let range = |a: f64, b: f64, n: usize| ((a.min(b) - half).max(0.0) as usize)..((a.max(b) + half + 1.0).clamp(0.0, n as f64) as usize);
                for y in range(y0, y1, height) {
                    for x in range(x0, x1, width) {
                        let (px, py) = (x as f64 + 0.5 - x0, y as f64 + 0.5 - y0);
                        let t = ((px * dx + py * dy) / l2).clamp(0.0, 1.0);
                        if (px - dx * t).hypot(py - dy * t) <= half {
                            on.insert(y * width + x);
                            b = [b[0].min(x), b[1].min(y), b[2].max(x + 1), b[3].max(y + 1)];
                        }
                    }
                }
            }
            // (each place of the picture searched is one or more here)
            let r = (long / f64::from(EDGE) * 0.75).max(0.75);
            for p in l.beside.iter().map(|p| frame.mask_to_norm(*p)).map(|p| (p.x * w, p.y * h)) {
                for y in ((p.1 - r).max(0.0) as usize)..((p.1 + r).ceil().clamp(0.0, h) as usize) {
                    for x in ((p.0 - r).max(0.0) as usize)..((p.0 + r).ceil().clamp(0.0, w) as usize) {
                        if on.insert(y * width + x) {
                            b = [b[0].min(x), b[1].min(y), b[2].max(x + 1), b[3].max(y + 1)];
                        }
                    }
                }
            }
            let area = Area::of((width, height), b, |x, y| on.contains(&(y * width + x)))?;
            let stays = l.doubtful.then_some(Stays::Covering);
            let fill = if l.covering { Fill::Model } else { Fill::Sky };
            Some(Found { area, stays, fill })
        })
        .collect()
}
