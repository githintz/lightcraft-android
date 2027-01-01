//! Whether photos that stitch were taken as a panorama: does the camera sweep across a scene, each shot bringing new
//! parts of it, or do the photos show one thing again and again (a portrait session, a burst)? Photos of one
//! background align too, so that they stitch says little. Used for suggestions only: a panorama a person asks for is
//! made whatever this says.
//!
//! The limits were set with three real panoramas (2.0 to 2.9 times as wide as one photo, at most 0.14 of the overlaps
//! different) and 65 sets cut from clips in which a camera follows a person (at most 1.5 times, up to 0.63).

use rayon::prelude::*;
use serde::Serialize;

use super::camera::Camera;
use crate::frame::Frame;
use crate::linalg;

/// The fewest photos that show a sweep.
pub const MIN_PHOTOS: usize = 3;
/// A shot brings something new when at least this much of it is in no shot before it.
const NEW: f64 = 0.12;
/// How far (in frames) the directions of a panorama lie apart at least: half a frame more than one photo shows.
const WIDER: f64 = 0.5;
/// Shots less than this far apart (in frames) stand on one spot.
const SAME: f64 = 0.06;
/// How far the lens the alignment found may be from the one the photo names.
const LENS: std::ops::RangeInclusive<f64> = 0.5..=2.0;
/// How much of what two shots both show may look different.
const MOVED: f64 = 0.3;
/// The long edge (pixels) at which overlaps are compared.
const EDGE: usize = 192;

/// What the photos' directions and overlaps say.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Sweep {
    /// Why this is no panorama, or nothing when it looks like one.
    pub fault: Option<Fault>,
    /// How many times as wide and as high as one photo the directions cover.
    pub wider: (f64, f64),
    /// The part of the shots after the first that brought something new.
    pub new: f64,
    /// The focal length found, as a multiple of the one in the photos' EXIF.
    pub lens: Option<f64>,
    /// The part of the overlaps that looks different.
    pub moved: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Fault {
    /// Too few of the photos fit together.
    TooFew,
    /// Hardly wider or higher than one photo.
    NotWider,
    /// Most shots show what the ones before them showed.
    NothingNew,
    /// The camera wandered back and forth.
    NotSteady,
    /// The lens doesn't fit: the alignment is wrong.
    Lens,
    /// Something large moved between the shots.
    Moved,
}

/// Judge the photos, given in the order they were taken, with the cameras found for them.
pub fn judge(frames: &[Frame], cams: &[Option<Camera>]) -> Sweep {
    let used: Vec<(&Frame, Camera)> = frames.iter().zip(cams).filter_map(|(f, c)| c.map(|c| (f, c))).collect();
    let at: Vec<(f64, f64)> = used.iter().map(|(f, c)| direction(f, c)).collect();
    let range = |v: &dyn Fn(&(f64, f64)) -> f64| at.iter().map(v).fold(f64::MIN, f64::max) - at.iter().map(v).fold(f64::MAX, f64::min);
    let (dx, dy) = if at.is_empty() { (0.0, 0.0) } else { (range(&|p| p.0), range(&|p| p.1)) };
    let new = newness(&used);
    let lens = lens(&used);
    let moved = moved(&used);
    let fault = if used.len() < MIN_PHOTOS || used.len() * 3 < frames.len() * 2 {
        Some(Fault::TooFew)
    } else if lens.is_some_and(|l| !LENS.contains(&l)) {
        Some(Fault::Lens)
    } else if dx.max(dy) < WIDER {
        Some(Fault::NotWider)
    } else if new < 0.7 {
        Some(Fault::NothingNew)
    } else if !steady(&at) {
        Some(Fault::NotSteady)
    } else if moved > MOVED {
        Some(Fault::Moved)
    } else {
        None
    };
    Sweep { fault, wider: (1.0 + dx, 1.0 + dy), new, lens, moved }
}

/// Where a camera looks, in widths and heights of its own frame.
fn direction(f: &Frame, c: &Camera) -> (f64, f64) {
    let d = c.ray(f.width() as f64 / 2.0, f.height() as f64 / 2.0);
    let wide = 2.0 * (f.width() as f64 / 2.0 / c.f).atan();
    let high = 2.0 * (f.height() as f64 / 2.0 / c.f).atan();
    (d[0].atan2(d[2]) / wide, (d[1] / linalg::norm(d)).clamp(-1.0, 1.0).asin() / high)
}

/// The part of the shots after the first of which at least [`NEW`] is in no shot before them.
fn newness(used: &[(&Frame, Camera)]) -> f64 {
    if used.len() < 2 {
        return 0.0;
    }
    const N: usize = 20;
    let fresh = (1..used.len())
        .filter(|&j| {
            let (f, c) = &used[j];
            let unseen = (0..N * N)
                .filter(|k| {
                    let (x, y) = (((k % N) as f64 + 0.5) / N as f64 * f.width() as f64, ((k / N) as f64 + 0.5) / N as f64 * f.height() as f64);
                    let d = c.ray(x, y);
                    !used[..j].iter().any(|(g, e)| e.project(d).is_some_and(|(u, v)| inside(g, u, v)))
                })
                .count();
            unseen as f64 >= NEW * (N * N) as f64
        })
        .count();
    fresh as f64 / (used.len() - 1) as f64
}

fn inside(f: &Frame, x: f64, y: f64) -> bool {
    x >= 0.0 && y >= 0.0 && x <= f.width() as f64 && y <= f.height() as f64
}

/// The directions go one way along a row or a column, or through rows (columns) one after the other.
fn steady(at: &[(f64, f64)]) -> bool {
    let turned: Vec<(f64, f64)> = at.iter().map(|p| (p.1, p.0)).collect();
    rows(at) || rows(&turned)
}

/// Rows along x: a new one begins where y changes by a good part of a frame. Each goes one way, and has as many
/// shots as the others, give or take one.
fn rows(at: &[(f64, f64)]) -> bool {
    let mut rows: Vec<Vec<(f64, f64)>> = Vec::new();
    for &p in at {
        match rows.last_mut() {
            Some(r) if (p.1 - r.iter().map(|q| q.1).sum::<f64>() / r.len() as f64).abs() < 0.3 => r.push(p),
            _ => rows.push(vec![p]),
        }
    }
    let (least, most) = rows.iter().fold((usize::MAX, 0), |(a, b), r| (a.min(r.len()), b.max(r.len())));
    if rows.len() > 1 && (least < 2 || most - least > 1) {
        return false;
    }
    // the rows go one way too
    let level: Vec<f64> = rows.iter().map(|r| r.iter().map(|q| q.1).sum::<f64>() / r.len() as f64).collect();
    one_way(&level) && rows.iter().all(|r| one_way(&r.iter().map(|p| p.0).collect::<Vec<_>>()))
}

/// The steps that are more than a wobble go one way: one in six may go back, for a shot taken again.
fn one_way(v: &[f64]) -> bool {
    let steps: Vec<f64> = v.windows(2).map(|w| w[1] - w[0]).filter(|s| s.abs() >= SAME).collect();
    let up = steps.iter().filter(|s| **s > 0.0).count();
    up.min(steps.len() - up) * 6 <= steps.len()
}

/// The focal length found, against the lens's own in the EXIF.
fn lens(used: &[(&Frame, Camera)]) -> Option<f64> {
    let mut v: Vec<f64> = used.iter().filter_map(|(f, c)| super::exif_focal(f).map(|own| c.f / own)).collect();
    v.sort_by(f64::total_cmp);
    v.get(v.len() / 2).copied()
}

/// A small grey picture: its width, height, pixels (square root of the light), and its size against the frame.
struct Small {
    w: usize,
    h: usize,
    p: Vec<f32>,
    s: f64,
}

fn small(f: &Frame) -> Small {
    let s = (EDGE as f64 / f.width().max(f.height()).max(1) as f64).min(1.0);
    let (w, h) = (((f.width() as f64 * s) as usize).max(1), ((f.height() as f64 * s) as usize).max(1));
    let p = (0..w * h)
        .into_par_iter()
        .map(|k| {
            let span = |i: usize, n: usize, full: usize| (i * full / n, ((i + 1) * full / n).clamp(i * full / n + 1, full.max(1)));
            let ((x0, x1), (y0, y1)) = (span(k % w, w, f.width()), span(k / w, h, f.height()));
            // a few pixels of each patch are enough
            let (sx, sy) = (((x1 - x0) / 4).max(1), ((y1 - y0) / 4).max(1));
            let (mut sum, mut n) = (0.0f32, 0.0f32);
            for y in (y0..y1).step_by(sy) {
                for x in (x0..x1).step_by(sx) {
                    let q = f.image.data[y * f.image.width + x];
                    sum += 0.25 * q[0] + 0.5 * q[1] + 0.25 * q[2];
                    n += 1.0;
                }
            }
            (sum / n).max(0.0).sqrt()
        })
        .collect();
    Small { w, h, p, s }
}

impl Small {
    fn at(&self, x: f64, y: f64) -> Option<f32> {
        let (x, y) = (x * self.s - 0.5, y * self.s - 0.5);
        if x < 0.0 || y < 0.0 || x >= (self.w - 1) as f64 || y >= (self.h - 1) as f64 {
            return None;
        }
        let (i, j) = (x as usize, y as usize);
        let (a, b) = ((x - i as f64) as f32, (y - j as f64) as f32);
        let g = |i: usize, j: usize| self.p[j * self.w + i];
        Some((g(i, j) * (1.0 - a) + g(i + 1, j) * a) * (1.0 - b) + (g(i, j + 1) * (1.0 - a) + g(i + 1, j + 1) * a) * b)
    }
}

/// Over every two shots that share a good part: how much of it looks different (patches that don't match even when
/// moved a little, as near things are when the camera moves with the hands).
fn moved(used: &[(&Frame, Camera)]) -> f64 {
    const P: usize = 12;
    const SHIFTS: [f64; 5] = [0.0, -1.5, 1.5, -3.0, 3.0];
    let pics: Vec<Small> = used.iter().map(|(f, _)| small(f)).collect();
    let pairs: Vec<(usize, usize)> = (0..used.len()).flat_map(|i| (i + 1..used.len()).map(move |j| (i, j))).collect();
    let parts: Vec<(usize, usize)> = pairs
        .par_iter()
        .map(|&(i, j)| {
            let (a, b) = (&pics[i], &pics[j]);
            let (mut told, mut other) = (0, 0);
            for by in 0..b.h / P {
                for bx in 0..b.w / P {
                    let own: Vec<f32> = (0..P * P).map(|k| b.p[(by * P + k / P) * b.w + bx * P + k % P]).collect();
                    let Some(own) = flat(own) else { continue };
                    let best = SHIFTS
                        .iter()
                        .flat_map(|sy| SHIFTS.iter().map(move |sx| (*sx, *sy)))
                        .filter_map(|(sx, sy)| {
                            let there: Option<Vec<f32>> = (0..P * P)
                                .map(|k| {
                                    let (x, y) = ((bx * P + k % P) as f64 + 0.5, (by * P + k / P) as f64 + 0.5);
                                    let (u, v) = used[i].1.project(used[j].1.ray(x / b.s, y / b.s))?;
                                    a.at(u + sx / a.s, v + sy / a.s)
                                })
                                .collect();
                            // (a patch that is even in the other shot doesn't match this one, which isn't)
                            there.map(|t| flat(t).map_or(0.0, |t| own.iter().zip(&t).map(|(p, q)| p * q).sum::<f32>()))
                        })
                        .reduce(f32::max);
                    if let Some(best) = best {
                        told += 1;
                        other += usize::from(best < 0.55);
                    }
                }
            }
            (told, other)
        })
        .filter(|(told, _)| *told >= 8)
        .collect();
    let (told, other) = parts.iter().fold((0, 0), |(a, b), p| (a + p.0, b + p.1));
    if told == 0 { 0.0 } else { other as f64 / told as f64 }
}

/// A patch without its mean, its length 1; nothing for an even one (sky, a wall), which says nothing.
fn flat(mut v: Vec<f32>) -> Option<Vec<f32>> {
    let mean = v.iter().sum::<f32>() / v.len() as f32;
    v.iter_mut().for_each(|p| *p -= mean);
    let len = v.iter().map(|p| p * p).sum::<f32>().sqrt();
    (len > 0.04 * mean.max(1e-3) * (v.len() as f32).sqrt()).then(|| v.into_iter().map(|p| p / len).collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    use lightcraft_raster::Rgb32f;

    /// Judge views of the canyon at these yaws (degrees), 320 x 214 pixels of about 44° each.
    fn views(yaws: &[f64]) -> Vec<Frame> {
        crate::synth::pano_views(320, 214, 400.0, yaws).unwrap().into_iter().map(|i| Frame::from_linear_rec2020(i, None)).collect()
    }

    fn judged(frames: &[Frame]) -> Sweep {
        let (cams, ..) = super::super::register(frames, &|_, _| true).unwrap();
        judge(frames, &cams)
    }

    #[test]
    fn a_sweep_is_a_panorama() {
        for yaws in [vec![-45.0, -22.0, 0.0, 22.0, 45.0], vec![40.0, 18.0, -4.0], vec![-30.0, -29.5, -8.0, 14.0, 35.0]] {
            let s = judged(&views(&yaws));
            assert_eq!(s.fault, None, "{yaws:?}: {s:?}");
            assert!(s.moved < 0.15, "{yaws:?}: {s:?}");
        }
    }

    #[test]
    fn one_scene_again_and_again_is_none() {
        assert_eq!(judged(&views(&[0.0, 1.0, -2.0, 3.0, 0.5])).fault, Some(Fault::NotWider));
        // framed anew for every shot, far enough to come out wide
        let s = judged(&views(&[0.0, 14.0, -12.0, 10.0, -6.0, 3.0]));
        assert!(matches!(s.fault, Some(Fault::NothingNew | Fault::NotSteady)), "{s:?}");
    }

    #[test]
    fn someone_followed_by_the_camera_is_none() {
        // a figure that stays in the middle of the picture while the background goes by
        let mut frames = views(&[-30.0, -15.0, 0.0, 15.0, 30.0]);
        for f in &mut frames {
            let w = f.image.width;
            f.image = Rgb32f::from_fn(w, f.image.height, |x, y| {
                if (95..225).contains(&x) && y > 30 {
                    let v = 0.15 + 0.5 * (((x / 9 + y / 11) % 3) as f32 / 3.0) + 0.1 * ((x * 7 + y * 13) % 5) as f32 / 5.0;
                    [v, v * 0.6, v * 0.4]
                } else {
                    f.image.data[y * w + x]
                }
            });
        }
        if let Ok((cams, ..)) = super::super::register(&frames, &|_, _| true) {
            let s = judge(&frames, &cams);
            assert!(s.fault.is_some(), "{s:?}");
        }
    }

    #[test]
    fn rows_and_columns_are_steady_and_wandering_is_not() {
        let row = |y: f64, xs: &[f64]| xs.iter().map(|x| (*x, y)).collect::<Vec<_>>();
        let go = [0.0, 0.6, 1.2, 1.8];
        let back = [1.8, 1.2, 0.6, 0.0];
        assert!(steady(&row(0.0, &go)) && steady(&row(0.1, &back)));
        assert!(steady(&go.iter().map(|y| (0.02, *y)).collect::<Vec<_>>()), "upwards");
        assert!(steady(&[row(0.0, &go), row(0.7, &go)].concat()), "row after row");
        assert!(steady(&[row(0.0, &go), row(0.7, &back), row(1.4, &go)].concat()), "to and fro");
        assert!(steady(&row(0.0, &[0.0, 0.5, 0.48, 1.0, 1.5])), "one taken twice");
        assert!(!steady(&row(0.0, &[0.0, 0.6, 0.1, 0.7, 0.2])));
        assert!(!steady(&[(0.0, 0.0), (0.5, 0.4), (-0.3, 0.1), (0.6, -0.3), (0.0, 0.5)]));
    }

    #[test]
    fn a_lens_that_does_not_fit_is_noticed() {
        let mut frames = views(&[-30.0, -8.0, 14.0]);
        let (cams, ..) = super::super::register(&frames, &|_, _| true).unwrap();
        for f in &mut frames {
            f.metadata.focal_length_35mm = Some(45.0);
        }
        assert_eq!(judge(&frames, &cams).fault, None);
        for f in &mut frames {
            f.metadata.focal_length_35mm = Some(135.0);
        }
        assert_eq!(judge(&frames, &cams).fault, Some(Fault::Lens));
    }
}
