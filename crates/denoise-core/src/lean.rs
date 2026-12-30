//! [`crate::run::denoise_bayer`] for a phone: one tile at a time on a model that uses every core itself, the picture
//! kept in half floats (6 bytes a pixel, as the saved product has them anyway), and the tiles somebody is looking at
//! first, handed out as soon as they are done.

use std::sync::atomic::Ordering;

use lightcraft_raster::Rgb32f;
use rayon::prelude::*;

use crate::bayer::{Layout, TileRegion, pack_tile};
use crate::product::{from_f16, to_f16};
use crate::run::{Control, Error, Params, TileRunner, allocate, check, finish_tile};
use crate::tiles::{starts, weight};

/// A part of a picture in pixels: `x0..x1` by `y0..y1`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Area {
    pub x0: usize,
    pub y0: usize,
    pub x1: usize,
    pub y1: usize,
}

impl Area {
    pub fn is_empty(self) -> bool {
        self.x1 <= self.x0 || self.y1 <= self.y0
    }

    fn contains(self, o: Area) -> bool {
        o.x0 >= self.x0 && o.y0 >= self.y0 && o.x1 <= self.x1 && o.y1 <= self.y1
    }

    fn meets(self, o: Area) -> bool {
        self.x0 < o.x1 && o.x0 < self.x1 && self.y0 < o.y1 && o.y0 < self.y1
    }

    fn with(self, o: Area) -> Area {
        Area { x0: self.x0.min(o.x0), y0: self.y0.min(o.y0), x1: self.x1.max(o.x1), y1: self.y1.max(o.y1) }
    }

    fn within(self, width: usize, height: usize) -> Area {
        Area { x0: self.x0.min(width), y0: self.y0.min(height), x1: self.x1.min(width), y1: self.y1.min(height) }
    }
}

/// Camera RGB in half floats.
pub struct HalfRgb {
    pub width: usize,
    pub height: usize,
    pub data: Vec<[u16; 3]>,
}

impl HalfRgb {
    /// The pixels of `area` (which must lie inside the picture) as ordinary floats.
    pub fn part(&self, area: Area) -> Option<Rgb32f> {
        if area.is_empty() || area.x1 > self.width || area.y1 > self.height {
            return None;
        }
        let (w, h) = (area.x1 - area.x0, area.y1 - area.y0);
        let mut data = allocate(w * h, [0f32; 3]).ok()?;
        data.par_chunks_mut(w).enumerate().for_each(|(j, row)| {
            let from = (area.y0 + j) * self.width + area.x0;
            for (to, px) in row.iter_mut().zip(self.data.get(from..from + w).unwrap_or(&[])) {
                *to = px.map(from_f16);
            }
        });
        Some(Rgb32f { width: w, height: h, data })
    }
}

/// What somebody is looking at while the picture is being made.
pub struct Looking<'a> {
    /// The part on the screen now (it may move while the tiles run), if any.
    pub at: &'a (dyn Fn() -> Option<Area> + Sync),
    /// That part is finished: the picture so far, and the area of it that is done for good.
    pub done: &'a mut dyn FnMut(&HalfRgb, Area),
}

/// Denoise (and demosaic) a normalised mosaic as [`crate::run::denoise_bayer`] does, one tile at a time.
pub fn denoise_bayer_lean(
    mosaic: &[f32],
    (width, height): (usize, usize),
    layout: Layout,
    runner: &dyn TileRunner,
    p: &Params,
    ctl: &Control<'_>,
    mut looking: Option<Looking<'_>>,
) -> Result<HalfRgb, Error> {
    let pixels = check(mosaic, width, height, layout, p)?;
    let (nx, ny) = layout.cells(width, height);
    let (sx, sy) = (starts(nx, p.tile, p.overlap), starts(ny, p.tile, p.overlap));
    if sx.is_empty() || sy.is_empty() {
        return Err(Error::Input("the picture needs too many tiles".into()));
    }
    // a cell's weights over all tiles are a product of the two axes', so every tile is blended in with its final share
    let (across, down) = (Axis::new(&sx, nx, p), Axis::new(&sy, ny, p));
    let edge = |c: usize, origin: isize, n: usize| (origin + 2 * c as isize).clamp(0, n as isize) as usize;
    let (ox, oy) = layout.position(0, 0);
    let mut left: Vec<(usize, usize, Area)> = Vec::with_capacity(sx.len() * sy.len());
    for (j, &y0) in sy.iter().enumerate() {
        for (i, &x0) in sx.iter().enumerate() {
            let area = Area { x0: edge(x0, ox, width), y0: edge(y0, oy, height), x1: edge(x0 + p.tile, ox, width), y1: edge(y0 + p.tile, oy, height) };
            left.push((i, j, area));
        }
    }
    let total = left.len();
    let mut out = HalfRgb { width, height, data: allocate(pixels, [0u16; 3])? };
    let mut shown: Option<Area> = None;
    while !left.is_empty() {
        if ctl.cancel.is_some_and(|c| c.load(Ordering::Relaxed)) {
            return Err(Error::Cancelled);
        }
        let at = looking.as_ref().and_then(|l| (l.at)()).map(|a| a.within(width, height)).filter(|a| !a.is_empty());
        let next = at.map_or(0, |a| nearest(&left, a));
        let (i, j, _) = left.remove(next);
        let (x0, y0) = (sx.get(i).copied().unwrap_or(0), sy.get(j).copied().unwrap_or(0));
        let edges = (i > 0, i + 1 < sx.len(), j > 0, j + 1 < sy.len());
        let mut input = allocate(4 * p.tile * p.tile, 0f32)?;
        let region = TileRegion { mosaic_size: (width, height), cell_origin: (x0 as isize, y0 as isize), tile_size: p.tile };
        if !pack_tile(mosaic, layout, region, &mut input) {
            return Err(Error::Input("a tile could not be packed".into()));
        }
        let mut tile = runner.run(&input)?;
        let side = 2 * p.tile;
        if tile.len() != 3 * side * side {
            return Err(Error::Model(format!("{} numbers for a tile, not the {} expected", tile.len(), 3 * side * side)));
        }
        if tile.iter().any(|v| !v.is_finite()) {
            return Err(Error::Model("numbers that are not finite".into()));
        }
        finish_tile(&input, &mut tile, p, edges);
        if tile.iter().any(|v| !v.is_finite()) {
            return Err(Error::Model("numbers that are not finite after scale matching or highlight protection".into()));
        }
        blend(&tile, &mut out, p.tile, (x0, y0), (ox, oy), across.share(i), down.share(j));
        if let Some(f) = ctl.progress {
            f(total - left.len(), total);
        }
        let done = |a: Area| !left.iter().any(|t| t.2.meets(a));
        if let (Some(l), Some(a)) = (looking.as_mut(), at)
            && !left.is_empty()
            && !shown.is_some_and(|s| s.contains(a))
            && done(a)
        {
            // with what was shown before, when everything between is done too
            let a = shown.map(|s| s.with(a)).filter(|&s| done(s)).unwrap_or(a);
            shown = Some(a);
            (l.done)(&out, a);
        }
    }
    Ok(out)
}

/// The tile to run next for somebody looking at `at`: one of its own, else the nearest to it.
fn nearest(left: &[(usize, usize, Area)], at: Area) -> usize {
    let gap = |a0: usize, a1: usize, b0: usize, b1: usize| b0.saturating_sub(a1).max(a0.saturating_sub(b1));
    let away = |t: &Area| {
        let (dx, dy) = (gap(t.x0, t.x1, at.x0, at.x1), gap(t.y0, t.y1, at.y0, at.y1));
        let centre = (t.x0 + t.x1).abs_diff(at.x0 + at.x1) + (t.y0 + t.y1).abs_diff(at.y0 + at.y1);
        (!t.meets(at), dx * dx + dy * dy, centre)
    };
    left.iter().enumerate().min_by_key(|(_, t)| away(&t.2)).map_or(0, |(i, _)| i)
}

/// The share each tile has in every one of its cells along one axis: its weight over all tiles' weights there.
struct Axis(Vec<Vec<f32>>);

impl Axis {
    fn new(starts: &[usize], cells: usize, p: &Params) -> Axis {
        let own = |i: usize, c: usize| weight(c, p.tile, p.overlap, i > 0, i + 1 < starts.len());
        let mut sum = vec![0f32; cells.max(p.tile)];
        for (i, &s) in starts.iter().enumerate() {
            for c in 0..p.tile {
                if let Some(v) = sum.get_mut(s + c) {
                    *v += own(i, c);
                }
            }
        }
        let share = |(i, &s): (usize, &usize)| (0..p.tile).map(|c| own(i, c) / sum.get(s + c).copied().filter(|v| *v > 0.0).unwrap_or(1.0)).collect();
        Axis(starts.iter().enumerate().map(share).collect())
    }

    fn share(&self, i: usize) -> &[f32] {
        self.0.get(i).map_or(&[], Vec::as_slice)
    }
}

/// Add a finished tile to the picture.
fn blend(tile: &[f32], out: &mut HalfRgb, t: usize, at: (usize, usize), origin: (isize, isize), wx: &[f32], wy: &[f32]) {
    let side = 2 * t;
    let (left, top) = (origin.0 + 2 * at.0 as isize, origin.1 + 2 * at.1 as isize);
    let y0 = top.max(0) as usize;
    let y1 = (top + side as isize).clamp(0, out.height as isize) as usize;
    let (x0, x1) = (left.max(0) as usize, (left + side as isize).clamp(0, out.width as isize) as usize);
    if y0 >= y1 || x0 >= x1 {
        return;
    }
    let width = out.width;
    out.data.par_chunks_mut(width).skip(y0).take(y1 - y0).enumerate().for_each(|(k, row)| {
        let v = (y0 + k) as isize - top;
        let v = v as usize;
        let (Some(&b), Some(row)) = (wy.get(v / 2), row.get_mut(x0..x1)) else { return };
        for (n, px) in row.iter_mut().enumerate() {
            let u = ((x0 + n) as isize - left) as usize;
            let w = b * wx.get(u / 2).copied().unwrap_or(0.0);
            let o = v * side + u;
            for (c, h) in px.iter_mut().enumerate() {
                let add = w * tile.get(c * side * side + o).copied().unwrap_or(0.0);
                *h = to_f16(if *h == 0 { add } else { from_f16(*h) + add });
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::manifest::Gain;
    use crate::run::denoise_bayer;
    use std::sync::Mutex;

    /// The cell's samples as RGB at twice the size, a little darker, remembering which tiles were asked for.
    struct Mock {
        tile: usize,
        first: Mutex<Vec<f32>>,
    }
    impl TileRunner for Mock {
        fn run(&self, input: &[f32]) -> Result<Vec<f32>, Error> {
            let (t, side) = (self.tile, 2 * self.tile);
            let plane = t * t;
            self.first.lock().unwrap().push(input[0]);
            let mut out = vec![0.0; 3 * side * side];
            for k in 0..plane {
                let rgb = [input[k], 0.5 * (input[plane + k] + input[2 * plane + k]), input[3 * plane + k]];
                for (c, v) in rgb.iter().enumerate() {
                    for (sy, sx) in [(0, 0), (0, 1), (1, 0), (1, 1)] {
                        out[c * side * side + (2 * (k / t) + sy) * side + 2 * (k % t) + sx] = v * 0.9;
                    }
                }
            }
            Ok(out)
        }
    }

    fn ramp(w: usize, h: usize) -> Vec<f32> {
        (0..w * h).map(|i| 0.02 + (i % w) as f32 * 0.002 + (i / w) as f32 * 0.003).collect()
    }

    fn params() -> Params {
        Params { tile: 32, overlap: 8, gain: Gain::None, clip: Some(0.99), parallel: 1 }
    }

    #[test]
    fn the_same_picture_as_the_ordinary_way_for_every_layout() {
        for (dx, dy) in [(0, 0), (1, 0), (0, 1), (1, 1)] {
            let (w, h) = (171, 135);
            let (m, layout) = (ramp(w, h), Layout { dx, dy });
            let mock = Mock { tile: 32, first: Default::default() };
            let whole = denoise_bayer(&m, w, h, layout, &mock, &params(), &Control::default()).unwrap();
            let lean = denoise_bayer_lean(&m, (w, h), layout, &mock, &params(), &Control::default(), None).unwrap();
            let lean = lean.part(Area { x0: 0, y0: 0, x1: w, y1: h }).unwrap();
            for (i, (a, b)) in whole.data.iter().zip(&lean.data).enumerate() {
                for c in 0..3 {
                    assert!((a[c] - b[c]).abs() < 2e-3, "{dx}{dy} at {},{}: {a:?} {b:?}", i % w, i / w);
                }
            }
        }
    }

    #[test]
    fn what_is_looked_at_comes_first_and_is_final_when_it_is_handed_out() {
        let (w, h) = (400, 300);
        let (m, layout) = (ramp(w, h), Layout { dx: 0, dy: 0 });
        let mock = Mock { tile: 32, first: Default::default() };
        let at = Area { x0: 300, y0: 220, x1: 360, y1: 280 };
        let done = std::sync::atomic::AtomicUsize::new(0);
        let mut parts: Vec<(usize, Area, Rgb32f)> = Vec::new();
        let count = |n: usize, _: usize| done.store(n, Ordering::Relaxed);
        let whole = denoise_bayer_lean(
            &m,
            (w, h),
            layout,
            &mock,
            &params(),
            &Control { cancel: None, progress: Some(&count) },
            Some(Looking { at: &|| Some(at), done: &mut |p, a| parts.push((done.load(Ordering::Relaxed), a, p.part(a).unwrap())) }),
        )
        .unwrap();
        let tiles = mock.first.lock().unwrap().len();
        assert_eq!(parts.len(), 1, "handed out once");
        let (after, area, part) = &parts[0];
        assert!(*after <= 6 && tiles > 20, "after {after} of {tiles} tiles");
        assert_eq!(*area, at);
        assert_eq!(part.data, whole.part(at).unwrap().data, "nothing changes it afterwards");
    }

    #[test]
    fn moving_on_shows_the_new_place_too() {
        let (w, h) = (400, 300);
        let (m, layout) = (ramp(w, h), Layout { dx: 0, dy: 0 });
        let mock = Mock { tile: 32, first: Default::default() };
        let done = std::sync::atomic::AtomicUsize::new(0);
        let here = Area { x0: 10, y0: 10, x1: 60, y1: 60 };
        let there = Area { x0: 330, y0: 10, x1: 380, y1: 60 };
        let mut seen = Vec::new();
        let count = |n: usize, _: usize| done.store(n, Ordering::Relaxed);
        denoise_bayer_lean(
            &m,
            (w, h),
            layout,
            &mock,
            &params(),
            &Control { cancel: None, progress: Some(&count) },
            Some(Looking {
                at: &|| Some(if done.load(Ordering::Relaxed) < 5 { here } else { there }),
                done: &mut |_, a| seen.push(a),
            }),
        )
        .unwrap();
        assert_eq!(seen.first(), Some(&here));
        assert!(seen.iter().any(|a| a.contains(there)), "{seen:?}");
    }

    #[test]
    fn it_stops_when_told_and_refuses_what_the_ordinary_way_refuses() {
        let stop = std::sync::atomic::AtomicBool::new(true);
        let mock = Mock { tile: 32, first: Default::default() };
        let (m, layout) = (ramp(100, 80), Layout { dx: 0, dy: 0 });
        let ctl = Control { cancel: Some(&stop), progress: None };
        assert!(matches!(denoise_bayer_lean(&m, (100, 80), layout, &mock, &params(), &ctl, None), Err(Error::Cancelled)));
        assert!(matches!(denoise_bayer_lean(&m, (99, 80), layout, &mock, &params(), &Control::default(), None), Err(Error::Input(_))));
        assert!(mock.first.lock().unwrap().is_empty());
    }
}
