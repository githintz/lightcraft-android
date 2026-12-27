//! Removing objects with a model outside the engine (a phone's own, as for the AI selections).
//!
//! [`Removal`] takes what the user chose, and hands out pictures of 512 × 512 to be filled one after
//! the other ([`Removal::next_step`], [`Removal::answer`]). The model decides what belongs there; the
//! fine texture, which it can't draw at the photo's own size, is taken from matching places of the
//! photo. The result is kept as a [`Patch`] of the photo before its edits, on a Fill spot
//! ([`lightcraft_develop::Spot::patch`]).
//!
//! What was chosen comes as a [`Selection`] over the photo as the editor shows it without its crop,
//! the coordinates spots have.

use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use lightcraft_develop::{DevelopSettings, Spot, SpotMode};
use lightcraft_geom::{Point, Rect};
use lightcraft_pipeline::geometry::Frame;
use lightcraft_pipeline::removal::{self, Patch, Placed};
use lightcraft_raster::resample::{Filter, resize};
use lightcraft_raster::{Plane, Rgb32f};

/// Side of the pictures the model fills.
pub const MODEL: usize = 512;
/// Most pixels worked on at once, and most of them drawn: a larger area is kept smaller than the photo.
const MAX_WORK: f64 = 6.0e6;
/// Most pixels held for all the things of one go.
const MAX_HELD: f64 = 14.0e6;
const MAX_DRAWN: f64 = 1.6e6;
/// More separate things than this in one go are taken together.
const MAX_THINGS: usize = 12;
/// How much wider than the thing the picture for the model is, and where the thing sits in it, by attempt.
const VIEWS: [(f64, f64, f64); 5] = [(3.0, 0.0, 0.0), (2.2, 0.1, -0.06), (4.0, -0.08, 0.05), (2.6, 0.0, 0.12), (3.4, 0.13, 0.0)];

/// What was chosen, 0 to 255, over the whole photo as shown without its crop.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Selection {
    pub width: usize,
    pub height: usize,
    pub data: Vec<u8>,
}

impl Selection {
    pub fn new(width: usize, height: usize, data: Vec<u8>) -> Option<Selection> {
        (width > 0 && height > 0 && width.checked_mul(height) == Some(data.len())).then_some(Selection { width, height, data })
    }

    fn at(&self, u: f64, v: f64) -> f32 {
        let (x, y) = (u * self.width as f64 - 0.5, v * self.height as f64 - 0.5);
        if !(-1.0..=self.width as f64).contains(&x) || !(-1.0..=self.height as f64).contains(&y) {
            return 0.0;
        }
        let g = |x: f64, y: f64| {
            let (x, y) = (x.clamp(0.0, (self.width - 1) as f64) as usize, y.clamp(0.0, (self.height - 1) as f64) as usize);
            f32::from(self.data[y * self.width + x]) / 255.0
        };
        let (x0, y0) = (x.floor(), y.floor());
        let (tx, ty) = ((x - x0) as f32, (y - y0) as f32);
        let (top, low) = (g(x0, y0) * (1.0 - tx) + g(x0 + 1.0, y0) * tx, g(x0, y0 + 1.0) * (1.0 - tx) + g(x0 + 1.0, y0 + 1.0) * tx);
        top * (1.0 - ty) + low * ty
    }
}

/// How far each place is from the nearest one that is `false`, in pixels; `edge`: past the border counts as `false`.
fn depth(on: &[bool], w: usize, h: usize, edge: bool) -> Vec<f32> {
    let (one, slant) = (1.0f32, std::f32::consts::SQRT_2);
    let mut d: Vec<f32> = on.iter().map(|v| if *v { f32::MAX } else { 0.0 }).collect();
    let past = if edge { 0.0 } else { f32::MAX };
    let get = |d: &[f32], x: isize, y: isize| if x < 0 || y < 0 || x >= w as isize || y >= h as isize { past } else { d[y as usize * w + x as usize] };
    for y in 0..h as isize {
        for x in 0..w as isize {
            let i = y as usize * w + x as usize;
            if d[i] > 0.0 {
                let n = (get(&d, x - 1, y) + one).min(get(&d, x, y - 1) + one).min(get(&d, x - 1, y - 1) + slant).min(get(&d, x + 1, y - 1) + slant);
                d[i] = d[i].min(n);
            }
        }
    }
    for y in (0..h as isize).rev() {
        for x in (0..w as isize).rev() {
            let i = y as usize * w + x as usize;
            if d[i] > 0.0 {
                let n = (get(&d, x + 1, y) + one).min(get(&d, x, y + 1) + one).min(get(&d, x + 1, y + 1) + slant).min(get(&d, x - 1, y + 1) + slant);
                d[i] = d[i].min(n);
            }
        }
    }
    d
}

/// `on` made wider by `by` pixels all round.
fn wider(on: &[bool], w: usize, h: usize, by: f32) -> Vec<bool> {
    let off: Vec<bool> = on.iter().map(|v| !v).collect();
    depth(&off, w, h, false).iter().map(|d| *d <= by).collect()
}

/// The separate things of `s`: near ones count as one.
fn things(s: &Selection) -> Vec<Selection> {
    let (w, h) = (s.width, s.height);
    let on: Vec<bool> = s.data.iter().map(|v| *v >= 128).collect();
    let near = wider(&on, w, h, (w.max(h) as f32 * 0.006).max(1.0));
    let mut label = vec![0usize; w * h];
    let mut count = 0;
    for start in 0..w * h {
        if !near[start] || label[start] != 0 {
            continue;
        }
        count += 1;
        label[start] = count;
        let mut todo = vec![start];
        while let Some(i) = todo.pop() {
            let (x, y) = (i % w, i / w);
            for (nx, ny) in [(x.wrapping_sub(1), y), (x + 1, y), (x, y.wrapping_sub(1)), (x, y + 1)] {
                if nx < w && ny < h && near[ny * w + nx] && label[ny * w + nx] == 0 {
                    label[ny * w + nx] = count;
                    todo.push(ny * w + nx);
                }
            }
        }
    }
    let mut size = vec![0usize; count + 1];
    label.iter().zip(&on).filter(|(_, on)| **on).for_each(|(l, _)| size[*l] += 1);
    let mut order: Vec<usize> = (1..=count).filter(|l| size[*l] > 0).collect();
    // (the small ones first: a large one then sees what became of them)
    order.sort_by_key(|l| size[*l]);
    let pick = |keep: &dyn Fn(usize) -> bool| Selection {
        width: w,
        height: h,
        data: s.data.iter().zip(&label).map(|(v, l)| if *l > 0 && keep(*l) { *v } else { 0 }).collect(),
    };
    if order.len() > MAX_THINGS {
        let rest = order.split_off(MAX_THINGS - 1);
        let mut out: Vec<Selection> = order.iter().map(|&l| pick(&|k| k == l)).collect();
        out.push(pick(&|k| rest.contains(&k)));
        return out;
    }
    order.iter().map(|&l| pick(&|k| k == l)).collect()
}

/// How the photo's light becomes a picture as the model knows them, and back: always invertible.
#[derive(Clone, Copy, Debug)]
struct Look {
    gain: f32,
}

const TO_SRGB: [[f32; 3]; 3] = [[1.660_49, -0.587_64, -0.072_85], [-0.124_55, 1.132_9, -0.008_35], [-0.018_15, -0.100_58, 1.118_73]];
const FROM_SRGB: [[f32; 3]; 3] = [[0.627_4, 0.329_28, 0.043_31], [0.069_1, 0.919_54, 0.011_36], [0.016_39, 0.088_01, 0.895_6]];

fn times(m: &[[f32; 3]; 3], v: [f32; 3]) -> [f32; 3] {
    std::array::from_fn(|r| m[r][0] * v[0] + m[r][1] * v[1] + m[r][2] * v[2])
}

impl Look {
    /// The one that shows `img` (outside `hole`) well: its middle tones in the middle, its bright ones not burnt out.
    fn of(img: &Rgb32f, hole: &[bool]) -> Look {
        let step = (img.data.len() / 40_000).max(1);
        let mut l: Vec<f32> =
            img.data.iter().zip(hole).step_by(step).filter(|(_, h)| !**h).map(|(p, _)| lightcraft_color::luminance_2020(*p)).filter(|v| v.is_finite()).collect();
        if l.is_empty() {
            return Look { gain: 1.0 };
        }
        l.sort_unstable_by(f32::total_cmp);
        let (middle, bright) = (l[l.len() / 2].max(1e-5), l[l.len() * 199 / 200].max(1e-5));
        Look { gain: (0.18 / middle).min(1.3 / bright).clamp(0.05, 4000.0) }
    }

    fn show(self, v: [f32; 3]) -> [f32; 3] {
        times(&TO_SRGB, v).map(|v| {
            let x = v * self.gain;
            let t = if x > 0.0 { 3.0 * x / (x + 2.0) } else { 1.5 * x };
            if t.abs() <= 0.003_130_8 { t * 12.92 } else { (1.055 * t.abs().powf(1.0 / 2.4) - 0.055).copysign(t) }
        })
    }

    fn light(self, v: [f32; 3]) -> [f32; 3] {
        let v = v.map(|v| {
            let t = if v.abs() <= 0.040_45 { v / 12.92 } else { ((v.abs() + 0.055) / 1.055).powf(2.4).copysign(v) };
            let t = t.min(2.9);
            (if t > 0.0 { 2.0 * t / (3.0 - t) } else { t / 1.5 }) / self.gain
        });
        times(&FROM_SRGB, v)
    }
}

/// A part of the photo being worked on.
struct Canvas {
    /// Where it lies on the photo as its file holds it, 0 to 1.
    area: [f64; 4],
    img: Rgb32f,
    look: Look,
    /// Still to be drawn.
    left: Vec<bool>,
    /// All that is drawn anew.
    hole: Vec<bool>,
    /// Chosen too, but another thing's: not to be looked at.
    others: Vec<bool>,
    /// Pixels of the canvas per pixel of the source.
    scale: f64,
    /// Long edge of the photo the canvas has the detail of.
    made_on: f64,
    /// The photo around it ([`Patch::around`], [`Patch::reference`]).
    around: [f64; 4],
    reference: Vec<Option<[f32; 3]>>,
    thin: bool,
}

impl Canvas {
    fn size(&self) -> (usize, usize) {
        (self.img.width, self.img.height)
    }

    fn at(&self, x: f64, y: f64) -> (f64, f64) {
        let a = self.area;
        (a[0] + (a[2] - a[0]) * x / self.img.width as f64, a[1] + (a[3] - a[1]) * y / self.img.height as f64)
    }

    /// The part `area` of a photo, `long` pixels along its long edge, to work on.
    fn over(area: [f64; 4], img: Rgb32f, scale: f64, long: f64) -> Canvas {
        Canvas {
            area,
            img,
            look: Look { gain: 1.0 },
            left: Vec::new(),
            hole: Vec::new(),
            others: Vec::new(),
            scale,
            made_on: long * scale,
            around: [0.0; 4],
            reference: Vec::new(),
            thin: false,
        }
    }

    fn whole(&self) -> [usize; 4] {
        [0, 0, self.img.width, self.img.height]
    }

    /// Where its drawn part `within` it lies, with a few pixels around it.
    fn drawn(&self, within: [usize; 4]) -> Option<[usize; 4]> {
        let w = self.img.width;
        let (mut x0, mut y0, mut x1, mut y1) = (within[2], within[3], 0, 0);
        for y in within[1]..within[3] {
            for x in (within[0]..within[2]).filter(|x| self.hole[y * w + x]) {
                (x0, y0, x1, y1) = (x0.min(x), y0.min(y), x1.max(x + 1), y1.max(y + 1));
            }
        }
        (x0 < x1).then(|| [x0.saturating_sub(3).max(within[0]), y0.saturating_sub(3).max(within[1]), (x1 + 3).min(within[2]), (y1 + 3).min(within[3])])
    }

    /// Draw what was removed on it (before it is shown as the model knows pictures).
    fn draw(&mut self, removed: &[Placed]) {
        if removed.is_empty() {
            return;
        }
        // (the photo's size only sets the shape: any size of the same shape does)
        let a = self.area;
        let (w, h) = (self.img.width as f64 / (a[2] - a[0]), self.img.height as f64 / (a[3] - a[1]));
        let mut frame = Frame::new((w.round() as usize).max(1), (h.round() as usize).max(1), &DevelopSettings::default(), true);
        frame.crop.rect = Rect { x0: a[0], y0: a[1], x1: a[2], y1: a[3] };
        let long = frame.px_per_long(self.img.width);
        removal::apply(&mut self.img, None, removed, &frame, long);
    }

    /// Note how the photo is around what is drawn `within` it.
    fn remember_around(&mut self, src: &Rgb32f, within: [usize; 4]) {
        let Some([x0, y0, x1, y1]) = self.drawn(within) else { return };
        let ((u0, v0), (u1, v1)) = (self.at(x0 as f64, y0 as f64), self.at(x1 as f64, y1 as f64));
        // around it: a third of its size, and never next to nothing
        let more = ((u1 - u0) * 0.35).max((v1 - v0) * 0.35).max(0.02);
        self.around = [u0 - more, v0 - more, u1 + more, v1 + more];
        let (w, h) = self.size();
        // (nothing drawn counts as surroundings, also not the soft edge of the thing itself)
        let kept_off = wider(&self.hole, w, h, 2.0);
        let a = self.area;
        self.reference = removal::surroundings(src, self.around, |u, v| {
            let (x, y) = ((u - a[0]) / (a[2] - a[0]) * w as f64, (v - a[1]) / (a[3] - a[1]) * h as f64);
            if !(0.0..w as f64).contains(&x) || !(0.0..h as f64).contains(&y) {
                // (further away than was worked on: the photo itself, if there is any)
                return (0.0..=1.0).contains(&u) && (0.0..=1.0).contains(&v);
            }
            !kept_off[y as usize * w + x as usize]
        });
    }

    /// The drawn part as kept pixels.
    fn keep(self, attempt: usize) -> Option<Patch> {
        let whole = self.whole();
        self.keep_within(attempt, whole)
    }

    /// [`Self::keep`], only what lies `within`.
    fn keep_within(self, attempt: usize, within: [usize; 4]) -> Option<Patch> {
        let [x0, y0, x1, y1] = self.drawn(within)?;
        let (w, h) = self.size();
        let area = self.hole.iter().filter(|h| **h).count() as f64;
        let (pw, ph) = (x1 - x0, y1 - y0);
        // soft over its outermost pixels, but not at the photo's own edge
        let soft = (3.0 * self.scale.max(0.34)) as f32;
        let deep = depth(&self.hole, w, h, false);
        let alpha = Plane::from_fn(pw, ph, |x, y| {
            let t = (deep[(y0 + y) * w + x0 + x] / (soft + 1.0)).min(1.0);
            t * t * (3.0 - 2.0 * t)
        });
        let mut pixels = Rgb32f::from_fn(pw, ph, |x, y| self.look.light(self.img.get(x0 + x, y0 + y)));
        // (away from what is drawn nothing is ever shown: one colour takes hardly any room in the file)
        let near = wider(&self.hole, w, h, 12.0);
        for (y, row) in pixels.data.chunks_exact_mut(pw).enumerate() {
            let is = |x: usize| near[(y0 + y) * w + x0 + x];
            let mut last = (0..pw).find(|x| is(*x)).map_or([0.0; 3], |x| row[x]);
            for (x, p) in row.iter_mut().enumerate() {
                if is(x) {
                    last = *p;
                } else {
                    *p = last;
                }
            }
        }
        let ((u0, v0), (u1, v1)) = (self.at(x0 as f64, y0 as f64), self.at(x1 as f64, y1 as f64));
        let finest = self.made_on * (MAX_DRAWN / area).sqrt().min((MAX_WORK / (w as f64 * h as f64)).sqrt());
        Some(Patch {
            rect: [u0, v0, u1, v1],
            pixels,
            alpha,
            around: self.around,
            reference: self.reference,
            made_on: self.made_on.round() as usize,
            limit: finest.round() as usize,
            attempt,
        })
    }
}

/// Pixels `x0, y0, x1, y1` of `src`, at `scale`.
fn piece(src: &Rgb32f, [x0, y0, x1, y1]: [usize; 4], scale: f64) -> Rgb32f {
    let mut img = Rgb32f::new(x1 - x0, y1 - y0);
    for (y, row) in img.data.chunks_exact_mut(x1 - x0).enumerate() {
        row.copy_from_slice(&src.data[(y0 + y) * src.width + x0..][..x1 - x0]);
    }
    if scale >= 1.0 {
        return img;
    }
    let size = |n: usize| ((n as f64 * scale).round() as usize).max(1);
    resize(&img, size(x1 - x0), size(y1 - y0), Filter::Mitchell)
}

/// A picture for the model.
struct Window {
    x: usize,
    y: usize,
    w: usize,
    h: usize,
    /// The part of it whose answer is taken.
    take: [usize; 4],
    small: Rgb32f,
    hole: Vec<bool>,
}

/// Something to remove, by itself.
#[derive(Clone, Debug, PartialEq)]
pub struct Thing {
    pub chosen: Selection,
    pub fill: Fill,
}

/// One thing removed: its kept pixels (a long line's in several pieces), and the spot that shows them.
#[derive(Clone, Debug, PartialEq)]
pub struct Made {
    pub patches: Vec<Patch>,
    pub spot: Spot,
}

/// A picture for the model, planes of red, green and blue from 0 to 1, and where it has to draw (1).
#[derive(Clone, Debug, PartialEq)]
pub struct Step {
    pub rgb: Vec<f32>,
    pub hole: Vec<f32>,
}

/// Cuts the parts of a photo to work on.
struct Cutter<'a> {
    src: &'a Rgb32f,
    /// The photo's shape in the editor, without its crop.
    frame: Frame,
    /// What was removed before.
    before: Vec<Placed>,
    attempt: usize,
}

impl Cutter<'_> {
    /// The places on a thing's outline, in pixels of the source.
    fn outline(&self, t: &Selection) -> Vec<(f64, f64)> {
        let on = |i: usize| t.data[i] >= 128;
        let edge = |i: &usize| {
            let (x, y) = (i % t.width, i / t.width);
            !(x > 0 && y > 0 && x + 1 < t.width && y + 1 < t.height && on(i - 1) && on(i + 1) && on(i - t.width) && on(i + t.width))
        };
        (0..t.data.len())
            .filter(|i| on(*i) && edge(i))
            .map(|i| {
                let p = self.frame.norm_to_mask(Point::new(((i % t.width) as f64 + 0.5) / t.width as f64, ((i / t.width) as f64 + 0.5) / t.height as f64));
                let q = removal::unturned(self.frame.orient, p);
                (q.x * self.src.width as f64, q.y * self.src.height as f64)
            })
            .collect()
    }

    /// Where a thing lies on the source, and how thick it is.
    fn reach(&self, t: &Selection) -> Option<Reach> {
        let on: Vec<bool> = t.data.iter().map(|v| *v >= 128).collect();
        let deep = depth(&on, t.width, t.height, true).into_iter().fold(0.0f32, f32::max);
        let (w, h) = (self.src.width as f64, self.src.height as f64);
        let n = on.iter().filter(|on| **on).count();
        let b = self.outline(t).into_iter().fold([f64::MAX, f64::MAX, f64::MIN, f64::MIN], |b, (x, y)| [b[0].min(x), b[1].min(y), b[2].max(x), b[3].max(y)]);
        // source pixels a place of the selection stands for
        let step = w.max(h) / t.width.max(t.height) as f64;
        let b = [(b[0] - step).max(0.0), (b[1] - step).max(0.0), (b[2] + step).min(w), (b[3] + step).min(h)];
        (n > 0 && b[2] - b[0] >= 1.0 && b[3] - b[1] >= 1.0)
            .then(|| Reach { b, thick: 2.0 * f64::from(deep) * step, area: n as f64 * step * step })
    }

    /// The part of the source something is removed on: from where to where across, and down.
    fn span(&self, g: &Reach) -> [(usize, usize); 2] {
        let (sw, sh) = (self.src.width, self.src.height);
        let (k, dx, dy) = VIEWS[self.attempt % VIEWS.len()];
        let (cx, cy) = ((g.b[0] + g.b[2]) / 2.0, (g.b[1] + g.b[3]) / 2.0);
        let span = |c: f64, side: f64, n: usize| {
            let side = side.min(n as f64);
            let a = (c - side / 2.0).clamp(0.0, n as f64 - side).floor() as usize;
            (a, ((a as f64 + side).ceil() as usize).min(n).max(a + 1))
        };
        if g.thin() {
            let m = (g.thick * 4.0).max(256.0);
            [span(cx, g.b[2] - g.b[0] + 2.0 * m, sw), span(cy, g.b[3] - g.b[1] + 2.0 * m, sh)]
        } else {
            let side = (g.long() * k).max(MODEL as f64);
            [span(cx + dx * g.long(), side, sw), span(cy + dy * g.long(), side, sh)]
        }
    }

    /// The part of the photo thing `t` is removed on, at most `most` pixels of it.
    fn cut(&self, t: &Selection, g: &Reach, later: &[&Selection], most: f64) -> Canvas {
        let (sw, sh) = (self.src.width, self.src.height);
        let thin = g.thin();
        let [(x0, x1), (y0, y1)] = self.span(g);
        let (w, h) = ((x1 - x0) as f64, (y1 - y0) as f64);
        let scale = 1.0f64.min((most / (w * h)).sqrt()).min((MAX_DRAWN / g.area).sqrt());
        let area = [x0 as f64 / sw as f64, y0 as f64 / sh as f64, x1 as f64 / sw as f64, y1 as f64 / sh as f64];
        let img = piece(self.src, [x0, y0, x1, y1], scale);
        let mut c = Canvas { thin, ..Canvas::over(area, img, scale, sw.max(sh) as f64) };
        c.draw(&self.before);
        let (cw, ch) = c.size();
        let by = (2.0 * scale).max(1.0) as f32;
        let own = wider(&self.on_canvas(&c, t), cw, ch, by);
        let mut others = vec![false; cw * ch];
        for o in later {
            others.iter_mut().zip(self.on_canvas(&c, o)).for_each(|(a, b)| *a |= b);
        }
        c.others = wider(&others, cw, ch, by).iter().zip(&own).map(|(o, own)| *o && !own).collect();
        c.left = own.clone();
        c.hole = own;
        let whole = c.whole();
        c.remember_around(self.src, whole);
        c
    }

    /// Which pixels of `c` the selection covers.
    fn on_canvas(&self, c: &Canvas, s: &Selection) -> Vec<bool> {
        let (w, h) = c.size();
        // (through the lens corrections on a grid: they bend slowly)
        const GRID: usize = 16;
        let (gw, gh) = (w.div_ceil(GRID) + 1, h.div_ceil(GRID) + 1);
        let nodes: Vec<Point> = (0..gw * gh)
            .map(|i| {
                let (u, v) = c.at((i % gw * GRID) as f64, (i / gw * GRID) as f64);
                self.frame.mask_to_norm(removal::turned(self.frame.orient, Point::new(u, v)))
            })
            .collect();
        let mut out = vec![false; w * h];
        for (y, row) in out.chunks_exact_mut(w).enumerate() {
            let (gy, ty) = (y / GRID, (y as f64 + 0.5) / GRID as f64 - (y / GRID) as f64);
            for (x, on) in row.iter_mut().enumerate() {
                let (gx, tx) = (x / GRID, (x as f64 + 0.5) / GRID as f64 - (x / GRID) as f64);
                let n = |i: usize, j: usize| nodes[(gy + j) * gw + gx + i];
                let mix = |f: &dyn Fn(Point) -> f64| {
                    let (a, b) = (f(n(0, 0)) * (1.0 - tx) + f(n(1, 0)) * tx, f(n(0, 1)) * (1.0 - tx) + f(n(1, 1)) * tx);
                    a * (1.0 - ty) + b * ty
                };
                *on = s.at(mix(&|p| p.x), mix(&|p| p.y)) >= 0.5;
            }
        }
        out
    }
}

/// Something being removed from a photo. The photo itself isn't kept: only the parts around what was chosen.
pub struct Removal {
    attempt: usize,
    todo: VecDeque<(Selection, Canvas)>,
    now: Option<(Selection, Canvas)>,
    window: Option<Window>,
    made: Vec<Made>,
    steps: usize,
    done: usize,
    /// How many things there are in all.
    count: usize,
}

impl Removal {
    /// Remove what `chosen` holds from the photo decoded as `src`, whose edit is `s` and whose
    /// uncropped shape is `frame`. `attempt` counts up for another answer.
    pub fn new(src: &Rgb32f, s: &DevelopSettings, frame: &Frame, chosen: &Selection, attempt: usize) -> Result<Removal, String> {
        Self::each(src, s, frame, things(chosen).into_iter().map(|chosen| Thing { chosen, fill: Fill::Model }).collect(), attempt)
    }

    /// [`Self::new`] for things already told apart, each removed as one, whatever it is made of.
    pub fn each(src: &Rgb32f, s: &DevelopSettings, frame: &Frame, things: Vec<Thing>, attempt: usize) -> Result<Removal, String> {
        if src.width < 16 || src.height < 16 {
            return Err("the photo is too small".into());
        }
        let c = Cutter { src, frame: frame.for_mask(true).into_owned(), before: removal::placed(src, s), attempt };
        let (sky, drawn): (Vec<Thing>, Vec<Thing>) = things.into_iter().partition(|t| t.fill == Fill::Sky);
        let reach = |all: Vec<Thing>| all.into_iter().filter_map(|t| c.reach(&t.chosen).map(|r| (t.chosen, r))).collect::<Vec<_>>();
        let (sky, found) = (reach(sky), reach(drawn));
        if sky.is_empty() && found.is_empty() {
            return Err("nothing was chosen".into());
        }
        let count = sky.len() + found.len();
        let steps = found.iter().map(|(_, r)| r.steps(attempt)).sum::<usize>();
        // the room there is, shared so that only the large ones are kept smaller than the photo
        let mut most = MAX_WORK.min(MAX_HELD / found.len().max(1) as f64);
        for _ in 0..8 {
            let size = |r: &Reach, most: f64| c.span(r).iter().fold(1.0, |a, (lo, hi)| a * (hi - lo) as f64).min(most);
            let left = MAX_HELD - found.iter().map(|(_, r)| size(r, most)).sum::<f64>();
            let large = found.iter().filter(|(_, r)| size(r, f64::MAX) > most).count();
            if left <= 0.0 || large == 0 || most >= MAX_WORK {
                break;
            }
            most = (most + left / large as f64).min(MAX_WORK);
        }
        let mut todo = VecDeque::new();
        for (i, (t, r)) in found.iter().enumerate() {
            let later: Vec<&Selection> = found[i + 1..].iter().chain(&sky).map(|(t, _)| t).collect();
            todo.push_back((t.clone(), c.cut(t, r, &later, most)));
        }
        let mut made = Vec::new();
        for (i, (t, r)) in sky.iter().enumerate() {
            let lines = sky.iter().enumerate().filter(|(j, _)| *j != i).map(|(_, (t, _))| (t, true));
            let others: Vec<(&Selection, bool)> = lines.chain(found.iter().map(|(t, _)| (t, false))).collect();
            let patches = c.blended(t, r, &others);
            if !patches.is_empty() {
                made.push(Made { patches, spot: spot_over(t) });
            }
        }
        Ok(Removal { attempt, todo, now: None, window: None, made, steps, done: 0, count })
    }

    /// How many things are done, and how many there are.
    pub fn count(&self) -> (usize, usize) {
        (self.made.len().min(self.count), self.count)
    }

    /// How far it is, 0 to 1.
    pub fn progress(&self) -> f64 {
        if self.steps == 0 { 1.0 } else { (self.done as f64 / self.steps.max(self.done + 1) as f64).min(1.0) }
    }

    /// The next picture for the model; `None` when everything is drawn.
    pub fn next_step(&mut self) -> Option<Step> {
        loop {
            if self.now.is_none() {
                let (t, mut c) = self.todo.pop_front()?;
                c.draw(&self.made.iter().flat_map(|m| &m.patches).map(|p| Placed::of(p.clone())).collect::<Vec<_>>());
                let hidden: Vec<bool> = c.hole.iter().zip(&c.others).map(|(a, b)| *a || *b).collect();
                c.look = Look::of(&c.img, &hidden);
                let look = c.look;
                c.img.data.iter_mut().for_each(|p| *p = look.show(*p));
                self.now = Some((t, c));
            }
            let (_, c) = self.now.as_ref()?;
            let Some(win) = window(c, self.attempt) else {
                let (t, c) = self.now.take()?;
                if let Some(patch) = c.keep(self.attempt) {
                    self.made.push(Made { patches: vec![patch], spot: spot_over(&t) });
                }
                continue;
            };
            let n = MODEL * MODEL;
            let mut rgb = vec![0.0; 3 * n];
            for (i, p) in win.small.data.iter().enumerate() {
                (0..3).for_each(|k| rgb[k * n + i] = p[k].clamp(0.0, 1.0));
            }
            let hole = win.hole.iter().map(|h| if *h { 1.0 } else { 0.0 }).collect();
            self.window = Some(win);
            return Some(Step { rgb, hole });
        }
    }

    /// What the model drew for the last [`Self::next_step`]: planes of red, green and blue from 0 to 1.
    pub fn answer(&mut self, rgb: &[f32]) -> Result<(), String> {
        let n = MODEL * MODEL;
        if rgb.len() != 3 * n || rgb.iter().any(|v| !v.is_finite()) {
            return Err("the model's answer isn't a picture".into());
        }
        let (Some(win), Some((_, c))) = (self.window.take(), self.now.as_mut()) else { return Err("no picture was asked for".into()) };
        let mut guide = win.small.clone();
        for (i, p) in guide.data.iter_mut().enumerate().filter(|(i, _)| win.hole[*i]) {
            *p = std::array::from_fn(|k| rgb[k * n + i].clamp(0.0, 1.0));
        }
        let up = |i: &Rgb32f| if (win.w, win.h) == (MODEL, MODEL) { i.clone() } else { resize(i, win.w, win.h, Filter::Mitchell) };
        let cw = c.img.width;
        let part = |f: &dyn Fn(usize) -> bool| -> Vec<bool> { (0..win.w * win.h).map(|i| f((win.y + i / win.w) * cw + win.x + i % win.w)).collect() };
        let photo = Rgb32f::from_fn(win.w, win.h, |x, y| c.img.get(win.x + x, win.y + y));
        let draw = part(&|i| c.left[i]);
        let hidden = part(&|i| c.left[i] || c.others[i]);
        let smaller = win.w.max(win.h) as f64 / MODEL as f64;
        let out = textured(&up(&guide), &photo, &up(&win.small), &draw, &hidden, smaller, OWN_COLOUR);
        let [x0, y0, x1, y1] = win.take;
        for y in y0..y1 {
            for x in x0..x1 {
                let (i, j) = (y * cw + x, (y - win.y) * win.w + x - win.x);
                if c.left[i] {
                    c.img.data[i] = out.data[j];
                    c.left[i] = false;
                }
            }
        }
        self.done += 1;
        Ok(())
    }

    /// Everything that was removed, once [`Self::next_step`] has no more.
    pub fn made(self) -> Vec<Made> {
        self.made
    }
}

struct Reach {
    b: [f64; 4],
    thick: f64,
    area: f64,
}

impl Reach {
    fn long(&self) -> f64 {
        (self.b[2] - self.b[0]).max(self.b[3] - self.b[1])
    }
    /// A twig, a wire, a rope: drawn in short steps along it.
    fn thin(&self) -> bool {
        self.long() > 700.0 && self.long() > 8.0 * self.thick
    }
    fn step_side(&self, attempt: usize) -> f64 {
        ((self.thick * 8.0).clamp(MODEL as f64, 1024.0) * [1.0, 1.3, 0.85, 1.15, 1.5][attempt % 5]).max(MODEL as f64)
    }
    fn steps(&self, attempt: usize) -> usize {
        if self.thin() { (self.long() / (self.step_side(attempt) * 0.55)).ceil() as usize } else { 1 }
    }
}

/// The next window of `c` to be drawn; `None`: nothing is left.
fn window(c: &Canvas, attempt: usize) -> Option<Window> {
    let (w, h) = c.size();
    let left = || c.left.iter().enumerate().filter(|(_, l)| **l).map(|(i, _)| (i % w, i / w));
    left().next()?;
    let (x, y, ww, wh, take) = if c.thin {
        let deep = depth(&c.hole, w, h, true).into_iter().fold(0.0f32, f32::max);
        let g = Reach { b: [0.0; 4], thick: 2.0 * f64::from(deep), area: 0.0 };
        let side = g.step_side(attempt) as usize;
        let (ww, wh) = (side.min(w), side.min(h));
        // from one end of the longer way to the other
        let (mut lo, mut hi) = ((usize::MAX, usize::MAX), (0, 0));
        for (x, y) in left() {
            lo = (lo.0.min(x), lo.1.min(y));
            hi = (hi.0.max(x), hi.1.max(y));
        }
        let flat = hi.0 - lo.0 >= hi.1 - lo.1;
        let end = left().min_by_key(|&(x, y)| if flat { (x, y) } else { (y, x) })?;
        // the window is around what is left near that end
        let near: Vec<(usize, usize)> = left().filter(|&(x, y)| x.abs_diff(end.0) * 2 < ww && y.abs_diff(end.1) * 2 < wh).collect();
        let mean = |f: &dyn Fn(&(usize, usize)) -> usize| near.iter().map(f).sum::<usize>() / near.len().max(1);
        let place = |mean: usize, end: usize, side: usize, n: usize| {
            // (the end itself is well inside)
            let m = side / 6;
            let lo = (mean.saturating_sub(side / 2)).clamp((end + m).saturating_sub(side), end.saturating_sub(m));
            lo.min(n - side)
        };
        let (x, y) = (place(mean(&|p| p.0), end.0, ww, w), place(mean(&|p| p.1), end.1, wh, h));
        // what lies close to its border is drawn with the next one, unless nothing more comes there
        let margin = |at: usize, side: usize, n: usize, more: (bool, bool)| {
            let m = side / 7;
            (if more.0 && at > 0 { at + m } else { at }, if more.1 && at + side < n { at + side - m } else { at + side })
        };
        let past = |f: &dyn Fn(usize, usize) -> bool| left().any(|(x, y)| f(x, y));
        let (x0, x1) = margin(x, ww, w, (past(&|px, _| px < x), past(&|px, _| px >= x + ww)));
        let (y0, y1) = margin(y, wh, h, (past(&|_, py| py < y), past(&|_, py| py >= y + wh)));
        let take = [x0, y0, x1, y1];
        let holds = (x0..x1).contains(&end.0) && (y0..y1).contains(&end.1);
        (x, y, ww, wh, if holds { take } else { [x, y, x + ww, y + wh] })
    } else {
        (0, 0, w, h, [0, 0, w, h])
    };
    let part = Rgb32f::from_fn(ww, wh, |i, j| c.img.get(x + i, y + j));
    let small = resize(&part, MODEL, MODEL, Filter::Mitchell);
    // a place of the small picture is the hole's as soon as any of its pixels is
    let mut hole = vec![false; MODEL * MODEL];
    for j in 0..wh.max(MODEL) {
        for i in 0..ww.max(MODEL) {
            let (px, py) = (i * ww / ww.max(MODEL), j * wh / wh.max(MODEL));
            let k = (y + py) * w + x + px;
            if c.left[k] || c.others[k] {
                hole[(j * MODEL / wh.max(MODEL)) * MODEL + i * MODEL / ww.max(MODEL)] = true;
            }
        }
    }
    // (the filter that made it small reaches a little into the hole)
    let hole = wider(&hole, MODEL, MODEL, if ww > MODEL { 1.5 } else { 0.5 });
    Some(Window { x, y, w: ww, h: wh, take, small, hole })
}

/// `patch` with the fine detail of `src`, when that is a sharper source than the one it was made
/// on (a preview, before the original was there). What was drawn stays; `None`: it is as good already.
pub fn refined(patch: &Patch, src: &Rgb32f) -> Option<Patch> {
    let long = src.width.max(src.height);
    let to = (long.min(patch.limit) as f64).max(1.0);
    let more = to / patch.made_on.max(1) as f64;
    if more < 1.25 {
        return None;
    }
    // the hole, with as much of the photo around it as it is large
    let (rw, rh) = (patch.rect[2] - patch.rect[0], patch.rect[3] - patch.rect[1]);
    let m = rw.max(rh).max(0.03);
    let (sw, sh) = (src.width as f64, src.height as f64);
    let px = |v: f64, n: f64| (v * n).clamp(0.0, n);
    let (x0, x1) = (px(patch.rect[0] - m, sw).floor() as usize, px(patch.rect[2] + m, sw).ceil() as usize);
    let (y0, y1) = (px(patch.rect[1] - m, sh).floor() as usize, px(patch.rect[3] + m, sh).ceil() as usize);
    let (w, h) = ((x1 - x0) as f64, (y1 - y0) as f64);
    let scale = (to / long as f64).min((MAX_WORK * 1.5 / (w * h)).sqrt()).min(1.0);
    let img = piece(src, [x0, y0, x1, y1], scale);
    let area = [x0 as f64 / sw, y0 as f64 / sh, x1 as f64 / sw, y1 as f64 / sh];
    let (cw, ch) = (img.width, img.height);
    let at = |x: usize, y: usize| {
        let (u, v) = (area[0] + (area[2] - area[0]) * (x as f64 + 0.5) / cw as f64, area[1] + (area[3] - area[1]) * (y as f64 + 0.5) / ch as f64);
        ((u - patch.rect[0]) / rw * patch.pixels.width as f64, (v - patch.rect[1]) / rh * patch.pixels.height as f64)
    };
    let hole: Vec<bool> = (0..cw * ch)
        .map(|i| {
            let (x, y) = at(i % cw, i / cw);
            let inside = x >= 0.0 && y >= 0.0 && x < patch.alpha.width as f64 && y < patch.alpha.height as f64;
            inside && patch.alpha.get(x as usize, y as usize) > 0.02
        })
        .collect();
    let look = Look::of(&img, &hole);
    let mut whole = patch.clone();
    whole.alpha.data.iter_mut().for_each(|a| *a = if *a > 0.0 { 1.0 } else { 0.0 });
    let mut c = Canvas { look, hole, ..Canvas::over(area, img.clone(), scale, long as f64) };
    c.draw(&[Placed::on(whole, src)]);
    let show = |i: &Rgb32f| Rgb32f { width: cw, height: ch, data: i.data.iter().map(|p| look.show(*p)).collect() };
    let (photo, guide) = (show(&img), show(&c.img));
    let less = (((cw as f64 / more).round() as usize).max(8), ((ch as f64 / more).round() as usize).max(8));
    let blurred = resize(&resize(&photo, less.0, less.1, Filter::Mitchell), cw, ch, Filter::Mitchell);
    c.img = textured(&guide, &photo, &blurred, &c.hole, &c.hole, more, 0.0);
    let whole = c.whole();
    c.remember_around(src, whole);
    let mut better = c.keep(patch.attempt)?;
    better.limit = patch.limit;
    Some(better)
}

/// `guide` (what belongs in the hole, without fine detail) with the detail of the photo: for each
/// place of `draw`, the photo's own fine structure from where its coarse picture (`blurred`) looks
/// most alike. Nothing is taken from `hidden` places. `smaller`: how many pixels of the photo one
/// of the coarse picture stands for; `own_colour`: how much of that place's colour comes along.
fn textured(guide: &Rgb32f, photo: &Rgb32f, blurred: &Rgb32f, draw: &[bool], hidden: &[bool], smaller: f64, own_colour: f32) -> Rgb32f {
    const R: isize = 4;
    let (w, h) = (guide.width as isize, guide.height as isize);
    let mut out = guide.clone();
    if w <= 2 * R + 8 || h <= 2 * R + 8 {
        return out;
    }
    let at = |x: isize, y: isize| (y * w + x) as usize;
    // at the photo's own size only its finest grain is missing
    let own;
    let blurred = if smaller < 1.6 {
        let k = |n: isize| ((n as f64 / 1.6).round() as usize).max(8);
        own = resize(&resize(photo, k(w), k(h), Filter::Mitchell), w as usize, h as usize, Filter::Mitchell);
        &own
    } else {
        blurred
    };
    let strength = if smaller < 1.2 { 0.7 } else { 1.0 };
    let edge = |x: isize, y: isize| x < R || y < R || x >= w - R || y >= h - R;
    let near = wider(hidden, w as usize, h as usize, (R + 2) as f32 * std::f32::consts::SQRT_2);
    let bad: Vec<bool> = near.iter().enumerate().map(|(i, n)| *n || edge(i as isize % w, i as isize / w)).collect();
    if bad.iter().all(|b| *b) {
        return out;
    }
    let cost = |x: isize, y: isize, u: isize, v: isize, best: f32| {
        let mut s = 0.0f32;
        for j in (-R..=R).step_by(2) {
            for i in (-R..=R).step_by(2) {
                let (p, q) = (guide.data[at((x + i).clamp(0, w - 1), (y + j).clamp(0, h - 1))], blurred.data[at(u + i, v + j)]);
                s += (0..3).map(|c| (p[c] - q[c]).powi(2)).sum::<f32>();
            }
            if s >= best {
                return s;
            }
        }
        s
    };
    let mut state = 0x1395_84f3_d2c1_0b57u64;
    let mut random = |a: isize, b: isize| {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        a + (state % (b - a + 1).max(1) as u64) as isize
    };
    let places: Vec<(isize, isize)> = draw.iter().enumerate().filter(|(_, d)| **d).map(|(i, _)| (i as isize % w, i as isize / w)).collect();
    let mut best = vec![(0isize, 0isize, f32::MAX); (w * h) as usize];
    for &(x, y) in &places {
        let mut b = (0, 0, f32::MAX);
        for _ in 0..6 {
            let (u, v) = (random(R, w - R - 1), random(R, h - R - 1));
            if !bad[at(u, v)] {
                let c = cost(x, y, u, v, b.2);
                if c < b.2 {
                    b = (u, v, c);
                }
            }
        }
        best[at(x, y)] = b;
    }
    let inside = |x: isize, y: isize| x >= 0 && y >= 0 && x < w && y < h;
    for round in 0..5 {
        let forward = round % 2 == 0;
        let step = if forward { -1 } else { 1 };
        for k in 0..places.len() {
            let (x, y) = places[if forward { k } else { places.len() - 1 - k }];
            let mut b = best[at(x, y)];
            for (dx, dy) in [(step, 0), (0, step)] {
                let (nx, ny) = (x + dx, y + dy);
                if !inside(nx, ny) || !draw[at(nx, ny)] {
                    continue;
                }
                let n = best[at(nx, ny)];
                let (u, v) = (n.0 - dx, n.1 - dy);
                if n.2 < f32::MAX && inside(u, v) && !bad[at(u, v)] {
                    let c = cost(x, y, u, v, b.2);
                    if c < b.2 {
                        b = (u, v, c);
                    }
                }
            }
            let mut reach = w.max(h) / 2;
            while reach >= 1 && b.2 < f32::MAX {
                let (u, v) = ((b.0 + random(-reach, reach)).clamp(R, w - R - 1), (b.1 + random(-reach, reach)).clamp(R, h - R - 1));
                if !bad[at(u, v)] {
                    let c = cost(x, y, u, v, b.2);
                    if c < b.2 {
                        b = (u, v, c);
                    }
                }
                reach /= 3;
            }
            best[at(x, y)] = b;
        }
    }
    for &(x, y) in &places {
        let (mut sum, mut weight) = ([0.0f32; 3], 0.0f32);
        for j in -1..=1 {
            for i in -1..=1 {
                if !inside(x + i, y + j) || !draw[at(x + i, y + j)] {
                    continue;
                }
                let n = best[at(x + i, y + j)];
                let (u, v) = (n.0 - i, n.1 - j);
                if n.2 == f32::MAX || !inside(u, v) {
                    continue;
                }
                // (mostly its own match: many mixed would be smooth again)
                let k = if i == 0 && j == 0 { 4.0 } else { 0.25 / (1.0 + n.2) };
                let (p, b) = (photo.data[at(u, v)], blurred.data[at(u, v)]);
                // (part of the colour comes from the photo too: a model's leaves are greener than the real ones)
                let g = guide.data[at(x, y)];
                (0..3).for_each(|c| sum[c] += k * ((p[c] - b[c]) * strength + own_colour * (b[c] - g[c]).clamp(-0.12, 0.12)));
                weight += k;
            }
        }
        if weight > 0.0 {
            let p = &mut out.data[at(x, y)];
            (0..3).for_each(|c| p[c] += sum[c] / weight);
        }
    }
    out
}

/// How much of the matched place's own colour is taken over the model's.
const OWN_COLOUR: f32 = 0.35;

/// A Fill spot that covers what was chosen: where an app doesn't know the kept pixels.
fn spot_over(t: &Selection) -> Spot {
    let (w, h) = (t.width, t.height);
    let on: Vec<bool> = t.data.iter().map(|v| *v >= 128).collect();
    let deep = depth(&on, w, h, true);
    let most = deep.iter().fold(0.0f32, |a, b| a.max(*b));
    let long = w.max(h) as f32;
    let mut r = (most * 0.6).clamp(1.0f32.max(long * 0.001), long * 0.25);
    let mut points = Vec::new();
    for _ in 0..12 {
        points.clear();
        // dabs that reach the outline, a third of their size apart
        let gap = (r * 0.7).max(1.0);
        let mut taken: Vec<(f32, f32)> = Vec::new();
        for (i, d) in deep.iter().enumerate() {
            if *d < (r * 0.75).min(most) {
                continue;
            }
            let (x, y) = ((i % w) as f32, (i / w) as f32);
            if taken.iter().rev().take(400).all(|(a, b)| (a - x).hypot(b - y) >= gap) {
                taken.push((x, y));
                points.push(Point::new((f64::from(x) + 0.5) / w as f64, (f64::from(y) + 0.5) / h as f64));
            }
            if taken.len() > 240 {
                break;
            }
        }
        if points.len() <= 240 {
            break;
        }
        r *= 1.35;
    }
    Spot { mode: SpotMode::Fill, points, size: f64::from(r / long).clamp(0.001, 0.25), feather: 20.0, opacity: 100.0, source_offset: None, patch: None }
}

/// A selection found on the photo without its lens corrections (`found`, `w` × `h`, over the whole
/// photo as it is turned) as the editor shows the photo, on `width` × `height` places, and wider by
/// what a model's outline misses.
pub fn selected(frame: &Frame, found: &Selection, width: usize, height: usize) -> Selection {
    let frame = frame.for_mask(true);
    let mut on = vec![false; width * height];
    for (i, on) in on.iter_mut().enumerate() {
        let p = frame.norm_to_mask(Point::new(((i % width) as f64 + 0.5) / width as f64, ((i / width) as f64 + 0.5) / height as f64));
        *on = found.at(p.x, p.y) >= 0.5;
    }
    let (mut x0, mut y0, mut x1, mut y1) = (width, height, 0, 0);
    for (i, _) in on.iter().enumerate().filter(|(_, on)| **on) {
        (x0, y0, x1, y1) = (x0.min(i % width), y0.min(i / width), x1.max(i % width + 1), y1.max(i / width + 1));
    }
    let long = width.max(height) as f32;
    let size = x1.saturating_sub(x0).max(y1.saturating_sub(y0)) as f32;
    let by = (long * 0.004 + size * 0.03).min(long * 0.014);
    let wide = wider(&on, width, height, by);
    // a little more below, where it touches the ground
    let drop = (by * 0.6) as usize;
    let data = (0..width * height)
        .map(|i| if wide[i] || i >= drop * width && wide[i - drop * width] && size > 0.0 { 255 } else { 0 })
        .collect();
    Selection { width, height, data }
}

/// Where the kept pixels `patches` are shown, on `width` × `height` places of the photo as the editor shows it.
pub fn area_of(frame: &Frame, patches: &[Arc<Patch>], width: usize, height: usize) -> Selection {
    let frame = frame.for_mask(true);
    let data = (0..width * height)
        .map(|i| {
            let p = frame.norm_to_mask(Point::new(((i % width) as f64 + 0.5) / width as f64, ((i / width) as f64 + 0.5) / height as f64));
            let q = removal::unturned(frame.orient, p);
            let shows = |p: &Arc<Patch>| {
                let (r, a) = (p.rect, &p.alpha);
                let (x, y) = ((q.x - r[0]) / (r[2] - r[0]) * a.width as f64, (q.y - r[1]) / (r[3] - r[1]) * a.height as f64);
                x >= 0.0 && y >= 0.0 && x < a.width as f64 && y < a.height as f64 && a.get(x as usize, y as usize) > 0.02
            };
            if patches.iter().any(shows) { 255 } else { 0 }
        })
        .collect();
    Selection { width, height, data }
}

/// Where a library in `dir` keeps the pixels of removed objects.
pub fn dir(library: &Path) -> PathBuf {
    library.join("Removals")
}

/// The kept pixels edit `s` needs, each once.
pub fn needed(s: &DevelopSettings) -> Vec<String> {
    let mut ids: Vec<String> = s.spots.iter().filter_map(|sp| sp.patch.clone()).filter(|id| removal::is_id(id)).collect();
    ids.sort();
    ids.dedup();
    ids
}

/// The middle one of `v`; `None` when there is none.
fn median(v: &mut [f32]) -> Option<f32> {
    let m = v.len() / 2;
    (!v.is_empty()).then(|| *v.select_nth_unstable_by(m, f32::total_cmp).1)
}

pub mod found;
mod hanging;
pub mod lines;
pub mod people;
mod session;
pub mod sky;
pub use found::Fill;
pub use session::{RefineStart, RemovalStart};

#[cfg(test)]
mod tests;
