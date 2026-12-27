//! What is found in a photo to be removed, before anyone has chosen it: an area that is small in a
//! large photo, kept without the emptiness around it.

use lightcraft_geom::Point;
use lightcraft_pipeline::geometry::Frame;

use super::people::Found;
use super::{Selection, Thing, things, wider};

/// What takes the place of something removed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fill {
    /// What a model draws there.
    Model,
    /// The sky on both sides of it, carried across.
    Sky,
}

/// A part of something `whole` large that is chosen: pixels `x..x + width`, `y..y + height` of it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Area {
    pub whole: (usize, usize),
    pub x: usize,
    pub y: usize,
    pub width: usize,
    pub height: usize,
    pub on: Vec<bool>,
}

impl Area {
    /// The places of `x0..x1`, `y0..y1` of `whole` that `on` holds; `None`: there is none.
    pub(super) fn of(whole: (usize, usize), [x0, y0, x1, y1]: [usize; 4], on: impl Fn(usize, usize) -> bool) -> Option<Area> {
        let (x1, y1) = (x1.min(whole.0), y1.min(whole.1));
        let mut b = [usize::MAX, usize::MAX, 0, 0];
        for y in y0..y1 {
            for x in (x0..x1).filter(|x| on(*x, y)) {
                b = [b[0].min(x), b[1].min(y), b[2].max(x + 1), b[3].max(y + 1)];
            }
        }
        if b[2] == 0 {
            return None;
        }
        let (width, height) = (b[2] - b[0], b[3] - b[1]);
        let on = (0..width * height).map(|i| on(b[0] + i % width, b[1] + i / width)).collect();
        Some(Area { whole, x: b[0], y: b[1], width, height, on })
    }

    pub fn has(&self, x: usize, y: usize) -> bool {
        x >= self.x && y >= self.y && x < self.x + self.width && y < self.y + self.height && self.on[(y - self.y) * self.width + x - self.x]
    }

    pub fn count(&self) -> usize {
        self.on.iter().filter(|on| **on).count()
    }

    /// Left, top, right, bottom.
    pub(super) fn rect(&self) -> [usize; 4] {
        [self.x, self.y, self.x + self.width, self.y + self.height]
    }

    /// Its rectangle with `by` more on each side.
    pub(super) fn around(&self, by: usize) -> [usize; 4] {
        let r = self.rect();
        [r[0].saturating_sub(by), r[1].saturating_sub(by), (r[2] + by).min(self.whole.0), (r[3] + by).min(self.whole.1)]
    }

    /// How many places both have.
    pub(super) fn shared(&self, o: &Area) -> usize {
        let (a, b) = (self.rect(), o.rect());
        let (x0, y0, x1, y1) = (a[0].max(b[0]), a[1].max(b[1]), a[2].min(b[2]), a[3].min(b[3]));
        (y0..y1).map(|y| (x0..x1).filter(|x| self.has(*x, y) && o.has(*x, y)).count()).sum()
    }

    /// Both together.
    pub(super) fn with(&self, o: &Area) -> Area {
        let (a, b) = (self.rect(), o.rect());
        let r = [a[0].min(b[0]), a[1].min(b[1]), a[2].max(b[2]), a[3].max(b[3])];
        Area::of(self.whole, r, |x, y| self.has(x, y) || o.has(x, y)).unwrap_or_else(|| self.clone())
    }

    /// Wider by `by` places all round.
    pub(super) fn grown(&self, by: f32) -> Area {
        let r = self.around(by.ceil() as usize + 1);
        let (w, h) = (r[2] - r[0], r[3] - r[1]);
        let on: Vec<bool> = (0..w * h).map(|i| self.has(r[0] + i % w, r[1] + i / w)).collect();
        let on = wider(&on, w, h, by);
        Area::of(self.whole, r, |x, y| on[(y - r[1]) * w + x - r[0]]).unwrap_or_else(|| self.clone())
    }

    /// Over the whole of it, as what the user chose is given.
    pub fn selection(&self) -> Selection {
        let (width, height) = self.whole;
        let mut data = vec![0; width * height];
        for y in 0..self.height {
            for x in 0..self.width {
                if self.on[y * self.width + x] {
                    data[(self.y + y) * width + self.x + x] = 255;
                }
            }
        }
        Selection { width, height, data }
    }

    /// Something found on the photo without its lens corrections, as the editor shows the photo on
    /// `width` × `height` places. `None`: it isn't on it.
    pub(super) fn shown(&self, frame: &Frame, width: usize, height: usize) -> Option<Area> {
        let frame = frame.for_mask(true);
        let (sw, sh) = (self.whole.0 as f64, self.whole.1 as f64);
        let r = self.rect().map(|v| v as f64);
        // (lens corrections bend its edges: along them, not only their ends)
        let (mut lo, mut hi) = ((f64::MAX, f64::MAX), (f64::MIN, f64::MIN));
        for i in 0..=8 {
            let k = f64::from(i) / 8.0;
            let (x, y) = (r[0] + (r[2] - r[0]) * k, r[1] + (r[3] - r[1]) * k);
            for (x, y) in [(x, r[1]), (x, r[3]), (r[0], y), (r[2], y)] {
                let p = frame.mask_to_norm(Point::new(x / sw, y / sh));
                lo = (lo.0.min(p.x), lo.1.min(p.y));
                hi = (hi.0.max(p.x), hi.1.max(p.y));
            }
        }
        let place = |v: f64, n: usize, more: f64| (v * n as f64 + more).clamp(0.0, n as f64) as usize;
        let b = [place(lo.0, width, -2.0), place(lo.1, height, -2.0), place(hi.0, width, 3.0), place(hi.1, height, 3.0)];
        Area::of((width, height), b, |x, y| {
            let p = frame.norm_to_mask(Point::new((x as f64 + 0.5) / width as f64, (y as f64 + 0.5) / height as f64));
            let (u, v) = (p.x * sw, p.y * sh);
            u >= 0.0 && v >= 0.0 && self.has(u as usize, v as usize)
        })
    }
}

/// A photo as the models see it: display sRGB, 4 bytes a pixel.
#[derive(Clone, Copy)]
pub struct Picture<'a> {
    pub width: usize,
    pub height: usize,
    rgba: &'a [u8],
}

impl<'a> Picture<'a> {
    pub fn new(width: usize, height: usize, rgba: &'a [u8]) -> Option<Picture<'a>> {
        (width > 0 && height > 0 && width.checked_mul(height)?.checked_mul(4)? == rgba.len()).then_some(Picture { width, height, rgba })
    }

    /// How bright each pixel is, 0 to 255.
    pub(super) fn grey(&self) -> Vec<f32> {
        self.rgba.as_chunks::<4>().0.iter().map(|p| 0.299 * f32::from(p[0]) + 0.587 * f32::from(p[1]) + 0.114 * f32::from(p[2])).collect()
    }
}

/// `chosen` cut into what is removed one by one: the things that were `found`, and what the user
/// painted beside them. What was painted at a thing goes with it.
pub fn apart(found: &[Found], chosen: &Selection) -> Vec<Thing> {
    let (w, h) = (chosen.width, chosen.height);
    let found: Vec<&Found> = found.iter().filter(|f| f.area.whole == (w, h)).collect();
    let mut whose = vec![0usize; w * h];
    // (what a model draws takes the seam between it and a line in the sky)
    let mut order: Vec<(usize, &&Found)> = found.iter().enumerate().collect();
    order.sort_by_key(|(_, f)| f.fill == Fill::Sky);
    for (i, f) in order {
        for y in 0..f.area.height {
            for x in 0..f.area.width {
                let j = (f.area.y + y) * w + f.area.x + x;
                if f.area.on[y * f.area.width + x] && whose[j] == 0 && chosen.data[j] >= 128 {
                    whose[j] = i + 1;
                }
            }
        }
    }
    let mut own: Vec<Selection> = found.iter().map(|_| Selection { width: w, height: h, data: vec![0; w * h] }).collect();
    let mut rest = Selection { width: w, height: h, data: vec![0; w * h] };
    for (i, o) in whose.iter().enumerate().filter(|(i, _)| chosen.data[*i] >= 128) {
        if *o > 0 { &mut own[o - 1] } else { &mut rest }.data[i] = 255;
    }
    let mut out = Vec::new();
    for part in if rest.data.iter().any(|v| *v > 0) { things(&rest) } else { Vec::new() } {
        // (one beside it already, by what it touches most)
        let mut touches = vec![0usize; found.len()];
        for (i, _) in part.data.iter().enumerate().filter(|(_, v)| **v > 0) {
            for j in [i.wrapping_sub(1), i + 1, i.wrapping_sub(w), i + w] {
                if let Some(o) = whose.get(j).filter(|o| **o > 0) {
                    touches[o - 1] += 1;
                }
            }
        }
        match touches.iter().enumerate().max_by_key(|(_, n)| **n).filter(|(_, n)| **n > 0) {
            Some((o, _)) => own[o].data.iter_mut().zip(&part.data).for_each(|(a, b)| *a = (*a).max(*b)),
            None => out.push(Thing { chosen: part, fill: Fill::Model }),
        }
    }
    out.extend(own.into_iter().zip(&found).map(|(chosen, f)| Thing { chosen, fill: f.fill }));
    let size = |t: &Thing| t.chosen.data.iter().filter(|v| **v >= 128).count();
    out.retain(|t| size(t) > 4);
    // (the small ones first: a large one then sees what became of them)
    out.sort_by_cached_key(size);
    out
}
