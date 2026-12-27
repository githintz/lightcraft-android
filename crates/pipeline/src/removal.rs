//! Kept pixels of removed objects: what a model drew where something was taken out of the photo
//! ([`lightcraft_develop::Spot::patch`]).
//!
//! The pixels are the photo's own, before any edit (as decoded, before the white balance), on the
//! photo itself: not turned, not cropped and without lens corrections. So every edit works on them
//! as on the rest of the photo, and they stay in place when it is turned, straightened or corrected.
//!
//! The same photo can be decoded from its original or from a preview of it (another tone curve,
//! another size). A patch therefore remembers what its surroundings looked like when it was made
//! ([`Patch::reference`]), and is matched to those of the source at hand ([`fit`]): on the source it
//! was made on it goes back exactly as it was.
//!
//! What was removed is a file named after its content ([`store`]) in one of the folders given with
//! [`add_dir`]. A spot whose file isn't there is drawn as the Fill it also is. Something long and
//! narrow (a wire across the whole photo) is kept in several patches along it, all in one file.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError, RwLock};

use lightcraft_develop::DevelopSettings;
use lightcraft_geom::{Orientation, Point};
use lightcraft_raster::{Plane, Rgb32f};
use rayon::prelude::*;

use crate::Plan;
use crate::geometry::Frame;

/// Side of the grid the surroundings are remembered on.
pub const REF: usize = 32;
/// Extension of a patch's file.
pub const EXTENSION: &str = "lcpatch";
/// Most pixels a patch file may claim (a damaged one must not take the memory).
const MAX_PIXELS: usize = 16 << 20;
const MAGIC: &[u8; 8] = b"LCPATCH1";
/// Several patches in one file: this, how many, then each with its length before it.
const MAGIC_MANY: &[u8; 8] = b"LCPATCHN";
/// Most patches a file may claim.
const MAX_PIECES: usize = 256;
const HEADER: usize = 8 + 5 * 4 + 8 * 8;
/// Bytes of decoded patches kept in memory.
const KEPT_BYTES: usize = 64 << 20;

/// The pixels that take the place of something removed.
#[derive(Clone, Debug, PartialEq)]
pub struct Patch {
    /// Where the pixels lie on the photo as its file holds it: left, top, right, bottom, 0 to 1.
    pub rect: [f64; 4],
    /// The pixels, scene-linear as decoded. Those outside the hole are the photo's own.
    pub pixels: Rgb32f,
    /// How much of each pixel is shown.
    pub alpha: Plane,
    /// The area [`Self::reference`] covers: the hole and what is around it.
    pub around: [f64; 4],
    /// The mean colour of the photo in each cell of a [`REF`] × [`REF`] grid over [`Self::around`]
    /// when the patch was made; `None` where the hole is.
    pub reference: Vec<Option<[f32; 3]>>,
    /// Long edge, in pixels, of the source it was made on.
    pub made_on: usize,
    /// The most pixels along the photo's long edge a patch of this area would have, whatever the source.
    pub limit: usize,
    /// Which of the answers a model can give it is (counted from 0): asked the same way again, it gives the same.
    pub attempt: usize,
}

/// The tone code pixels are stored with: fine steps in the dark, the sign of sensor noise kept.
fn encode_tone(v: f32) -> u16 {
    let v = if v.is_finite() { v } else { 0.0 };
    let c = (v.abs().min(16.0) * 1024.0).ln_1p() / (16.0f32 * 1024.0).ln_1p() * 2047.0;
    (2048.0 + c.round().copysign(v)) as u16
}

fn decode_tone(c: u16) -> f32 {
    let c = f32::from(c.min(4095)) - 2048.0;
    ((c.abs() / 2047.0 * (16.0f32 * 1024.0).ln_1p()).exp_m1() / 1024.0).copysign(c)
}

impl Patch {
    /// The pixels as they come back from the file: what is drawn on the device that made it too.
    #[must_use]
    pub fn stored(&self) -> Patch {
        Patch::decode(&self.encode()).unwrap_or_else(|| self.clone())
    }

    pub fn encode(&self) -> Vec<u8> {
        let (w, h) = (self.pixels.width, self.pixels.height);
        let mut out = MAGIC.to_vec();
        for v in [w, h, self.made_on, self.limit, self.attempt] {
            out.extend((v.min(u32::MAX as usize) as u32).to_le_bytes());
        }
        for v in self.rect.iter().chain(&self.around) {
            out.extend(v.to_le_bytes());
        }
        // plane by plane, each code as its step from the one before: what deflate packs best
        let mut body = Vec::with_capacity(w * h * 7 + REF * REF * 13);
        body.extend(self.alpha.data.iter().map(|a| (a.clamp(0.0, 1.0) * 255.0).round() as u8));
        for c in 0..3 {
            let codes: Vec<u16> = self.pixels.data.iter().map(|p| encode_tone(p[c])).collect();
            let steps: Vec<u16> = codes
                .iter()
                .enumerate()
                .map(|(i, &v)| {
                    let before = if i % w > 0 { codes[i - 1] } else if i >= w { codes[i - w] } else { 2048 };
                    let d = i32::from(v) - i32::from(before);
                    ((d << 1) ^ (d >> 31)) as u16
                })
                .collect();
            body.extend(steps.iter().map(|s| (s >> 8) as u8));
            body.extend(steps.iter().map(|s| *s as u8));
        }
        for cell in &self.reference {
            body.push(u8::from(cell.is_some()));
            for v in cell.unwrap_or_default() {
                body.extend(v.to_le_bytes());
            }
        }
        out.extend(miniz_oxide::deflate::compress_to_vec_zlib(&body, 6));
        out
    }

    /// The patch in `bytes`; `None` when they are not one, or damaged.
    pub fn decode(bytes: &[u8]) -> Option<Patch> {
        if bytes.len() < HEADER || &bytes[..8] != MAGIC {
            return None;
        }
        let int = |i: usize| Some(u32::from_le_bytes(bytes.get(8 + i * 4..12 + i * 4)?.try_into().ok()?) as usize);
        let real = |i: usize| Some(f64::from_le_bytes(bytes.get(28 + i * 8..36 + i * 8)?.try_into().ok()?));
        let (w, h, made_on, limit, attempt) = (int(0)?, int(1)?, int(2)?, int(3)?, int(4)?);
        let n = w.checked_mul(h).filter(|n| (1..=MAX_PIXELS).contains(n))?;
        let area = |i: usize| -> Option<[f64; 4]> {
            let r = [real(i)?, real(i + 1)?, real(i + 2)?, real(i + 3)?];
            (r.iter().all(|v| v.is_finite() && (-0.5..=1.5).contains(v)) && r[2] > r[0] && r[3] > r[1]).then_some(r)
        };
        let (rect, around) = (area(0)?, area(4)?);
        let size = n * 7 + REF * REF * 13;
        let body = miniz_oxide::inflate::decompress_to_vec_zlib_with_limit(&bytes[HEADER..], size).ok().filter(|b| b.len() == size)?;
        let alpha = Plane { width: w, height: h, data: body[..n].iter().map(|a| f32::from(*a) / 255.0).collect() };
        let mut pixels = Rgb32f::new(w, h);
        for c in 0..3 {
            let (high, low) = (&body[n + c * 2 * n..][..n], &body[n + (c * 2 + 1) * n..][..n]);
            let mut codes = vec![0u16; n];
            for i in 0..n {
                let before = if i % w > 0 { codes[i - 1] } else if i >= w { codes[i - w] } else { 2048 };
                let z = i32::from(high[i]) << 8 | i32::from(low[i]);
                codes[i] = (i32::from(before) + ((z >> 1) ^ -(z & 1))).clamp(0, 4095) as u16;
                pixels.data[i][c] = decode_tone(codes[i]);
            }
        }
        let reference = body[n * 7..]
            .chunks_exact(13)
            .map(|b| {
                let v: [f32; 3] = std::array::from_fn(|c| f32::from_le_bytes([b[1 + c * 4], b[2 + c * 4], b[3 + c * 4], b[4 + c * 4]]));
                (b[0] == 1 && v.iter().all(|v| v.is_finite())).then_some(v)
            })
            .collect();
        Some(Patch { rect, pixels, alpha, around, reference, made_on, limit, attempt })
    }

    /// Pixels of the patch along the photo's long edge, for a photo of `w × h`.
    pub fn density(&self, w: f64, h: f64) -> f64 {
        let along = if w >= h { self.pixels.width as f64 / (self.rect[2] - self.rect[0]) } else { self.pixels.height as f64 / (self.rect[3] - self.rect[1]) };
        along.max(1.0)
    }

    fn bytes(&self) -> usize {
        self.pixels.data.len() * 16
    }
}

/// The mean colour of `src` in each cell of the grid over `around` that `keep` (0 to 1 on the photo) leaves in.
pub fn surroundings(src: &Rgb32f, around: [f64; 4], keep: impl Fn(f64, f64) -> bool + Sync) -> Vec<Option<[f32; 3]>> {
    let (w, h) = (src.width as f64, src.height as f64);
    let cell = |i: usize, a: f64, b: f64, n: f64| ((a + (b - a) * i as f64 / REF as f64) * n, (a + (b - a) * (i + 1) as f64 / REF as f64) * n);
    // (every pixel of a small cell, a grid of them in a large one)
    let places = |lo: f64, hi: f64, n: usize| -> Vec<usize> {
        let (a, b) = ((lo.max(0.0) as usize).min(n - 1), (hi.ceil().max(1.0) as usize).min(n));
        let b = b.max(a + 1);
        (a..b).step_by((b - a).div_ceil(64)).collect()
    };
    if src.width == 0 || src.height == 0 {
        return vec![None; REF * REF];
    }
    (0..REF * REF)
        .into_par_iter()
        .map(|i| {
            let ((x0, x1), (y0, y1)) = (cell(i % REF, around[0], around[2], w), cell(i / REF, around[1], around[3], h));
            if x1 <= 0.0 || y1 <= 0.0 || x0 >= w || y0 >= h {
                return None;
            }
            // (the whole cell has to be photo: its corners and its middle)
            let (u, v) = (|k: f64| (x0 + (x1 - x0) * k) / w, |k: f64| (y0 + (y1 - y0) * k) / h);
            if ![(0.0, 0.0), (1.0, 0.0), (0.0, 1.0), (1.0, 1.0), (0.5, 0.5)].iter().all(|&(a, b)| keep(u(a), v(b))) {
                return None;
            }
            let (mut sum, mut n) = ([0.0f64; 3], 0.0);
            let columns = places(x0, x1, src.width);
            for y in places(y0, y1, src.height) {
                for &x in &columns {
                    let p = src.get(x, y);
                    if p.iter().all(|v| v.is_finite()) {
                        for c in 0..3 {
                            sum[c] += f64::from(p[c]);
                        }
                        n += 1.0;
                    }
                }
            }
            (n > 0.0).then(|| sum.map(|s| (s / n) as f32))
        })
        .collect()
}

/// How a patch's tones become those of the source at hand, by channel: `ln(out) = a + b · ln(in)`,
/// and what is left of the difference around the hole, carried smoothly into it.
#[derive(Clone, Debug, PartialEq)]
pub struct Fit {
    a: [f32; 3],
    b: [f32; 3],
    rest: Vec<[f32; 3]>,
}

/// Added to a tone before its logarithm: below it is sensor noise.
const DARK: f32 = 1.0 / 2048.0;

fn log_tone(v: f32) -> f32 {
    (v.max(0.0) + DARK).ln()
}

impl Fit {
    #[inline]
    fn apply(&self, v: [f32; 3], u: f64, t: f64) -> [f32; 3] {
        let at = |k: f64| (k * REF as f64 - 0.5).clamp(0.0, (REF - 1) as f64);
        let (x, y) = (at(u), at(t));
        let (x0, y0) = (x as usize, y as usize);
        let (x1, y1) = ((x0 + 1).min(REF - 1), (y0 + 1).min(REF - 1));
        let (tx, ty) = ((x - x0 as f64) as f32, (y - y0 as f64) as f32);
        std::array::from_fn(|c| {
            let g = |x: usize, y: usize| self.rest[y * REF + x][c];
            let top = g(x0, y0) + (g(x1, y0) - g(x0, y0)) * tx;
            let low = g(x0, y1) + (g(x1, y1) - g(x0, y1)) * tx;
            (self.a[c] + self.b[c] * log_tone(v[c]) + top + (low - top) * ty).min(6.0).exp() - DARK
        })
    }
}

/// How `patch` has to change to belong to `src`; `None` when it already does: made on this source, or
/// on another size of it.
pub fn fit(patch: &Patch, src: &Rgb32f) -> Option<Fit> {
    let now = surroundings(src, patch.around, |_, _| true);
    let pairs: Vec<Option<([f32; 3], [f32; 3])>> =
        patch.reference.iter().zip(&now).map(|(was, is)| Some((was.as_ref()?.map(log_tone), is.as_ref()?.map(log_tone)))).collect();
    let known: Vec<&([f32; 3], [f32; 3])> = pairs.iter().flatten().collect();
    if known.len() < 8 {
        return None;
    }
    let mut off: Vec<f32> = known.iter().flat_map(|(p, q)| (0..3).map(|c| (p[c] - q[c]).abs())).collect();
    off.sort_unstable_by(f32::total_cmp);
    if off[off.len() / 2] < 0.012 && off[off.len() * 9 / 10] < 0.08 {
        return None;
    }
    let n = known.len() as f32;
    let (mut a, mut b) = ([0.0f32; 3], [1.0f32; 3]);
    for c in 0..3 {
        let (mx, my) = (known.iter().map(|k| k.0[c]).sum::<f32>() / n, known.iter().map(|k| k.1[c]).sum::<f32>() / n);
        let sxx = known.iter().map(|k| (k.0[c] - mx).powi(2)).sum::<f32>();
        let syy = known.iter().map(|k| (k.1[c] - my).powi(2)).sum::<f32>();
        // (held towards "the same contrast" where the surroundings are flat and say little about it)
        // and from the spread of both, so that busy surroundings don't make it flatter than it was
        b[c] = ((syy + 0.05 * n) / (sxx + 0.05 * n)).sqrt().clamp(0.4, 2.5);
        a[c] = my - b[c] * mx;
    }
    // what the line leaves over, spread smoothly from the surroundings over the hole
    let left: Vec<Option<[f32; 3]>> =
        pairs.iter().map(|p| p.map(|(p, q)| std::array::from_fn(|c| (q[c] - a[c] - b[c] * p[c]).clamp(-0.7, 0.7)))).collect();
    let rest = (0..REF * REF)
        .map(|i| {
            let (x, y) = ((i % REF) as f32, (i / REF) as f32);
            let (mut sum, mut weight) = ([0.0f32; 3], 1e-6f32);
            for (j, l) in left.iter().enumerate() {
                if let Some(l) = l {
                    let d2 = ((j % REF) as f32 - x).powi(2) + ((j / REF) as f32 - y).powi(2);
                    let w = 1.0 / (1.0 + d2).powi(2);
                    (0..3).for_each(|c| sum[c] += l[c] * w);
                    weight += w;
                }
            }
            sum.map(|s| s / weight)
        })
        .collect();
    Some(Fit { a, b, rest })
}

// ---- the files

static DIRS: RwLock<Vec<PathBuf>> = RwLock::new(Vec::new());
/// The patches of one file.
pub type Pieces = Arc<Vec<Arc<Patch>>>;
static KEPT: Mutex<Vec<(String, Pieces)>> = Mutex::new(Vec::new());
type FitEntry = (u64, String, Option<Arc<Fit>>);
static FITS: Mutex<Vec<FitEntry>> = Mutex::new(Vec::new());

/// Patches are looked for in `dir` too.
pub fn add_dir(dir: &Path) {
    let mut dirs = DIRS.write().unwrap_or_else(PoisonError::into_inner);
    if !dirs.iter().any(|d| d == dir) {
        dirs.push(dir.to_path_buf());
    }
}

/// Whether `id` can name a patch: it becomes a file name.
pub fn is_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// The file patch `id` has in `dir`.
pub fn file_in(dir: &Path, id: &str) -> PathBuf {
    dir.join(format!("{id}.{EXTENSION}"))
}

/// The name of a patch with this content.
pub fn id_of(bytes: &[u8]) -> String {
    use sha2::Digest as _;
    sha2::Sha256::digest(bytes).iter().take(16).map(|b| format!("{b:02x}")).collect()
}

/// Keep `patches`, one removed thing, in `dir`: their name.
pub fn store(dir: &Path, patches: &[Patch]) -> std::io::Result<String> {
    let bytes = encode(patches);
    let id = id_of(&bytes);
    let path = file_in(dir, &id);
    if !path.is_file() {
        std::fs::create_dir_all(dir)?;
        let part = path.with_extension("part");
        std::fs::write(&part, &bytes)?;
        std::fs::rename(&part, &path)?;
    }
    Ok(id)
}

/// A file's bytes for these patches.
pub fn encode(patches: &[Patch]) -> Vec<u8> {
    if let [one] = patches {
        return one.encode();
    }
    let mut out = MAGIC_MANY.to_vec();
    out.extend((patches.len() as u32).to_le_bytes());
    for p in patches {
        let bytes = p.encode();
        out.extend((bytes.len() as u32).to_le_bytes());
        out.extend(bytes);
    }
    out
}

/// The patches in a file's bytes; `None` when they are none, or damaged.
pub fn decode(bytes: &[u8]) -> Option<Vec<Patch>> {
    let Some(mut rest) = bytes.strip_prefix(MAGIC_MANY) else { return Some(vec![Patch::decode(bytes)?]) };
    let int = |rest: &mut &[u8]| {
        let (v, after) = rest.split_first_chunk::<4>()?;
        *rest = after;
        Some(u32::from_le_bytes(*v) as usize)
    };
    let n = int(&mut rest).filter(|n| (1..=MAX_PIECES).contains(n))?;
    let (mut out, mut pixels) = (Vec::with_capacity(n), 0);
    for _ in 0..n {
        let long = int(&mut rest)?;
        let (one, after) = rest.split_at_checked(long)?;
        rest = after;
        let p = Patch::decode(one)?;
        pixels += p.pixels.data.len();
        if pixels > 2 * MAX_PIXELS {
            return None;
        }
        out.push(p);
    }
    rest.is_empty().then_some(out)
}

/// What file `id` holds, from memory or the file; `None` when it isn't here, or damaged.
pub fn get(id: &str) -> Option<Pieces> {
    if !is_id(id) {
        return None;
    }
    {
        let mut kept = KEPT.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(i) = kept.iter().position(|k| k.0 == id) {
            let k = kept.remove(i);
            kept.push(k);
            return kept.last().map(|k| k.1.clone());
        }
    }
    let dirs = DIRS.read().unwrap_or_else(PoisonError::into_inner).clone();
    let bytes = dirs.iter().find_map(|d| std::fs::read(file_in(d, id)).ok())?;
    let patch: Pieces = Arc::new(decode(&bytes).filter(|_| id_of(&bytes) == id)?.into_iter().map(Arc::new).collect());
    let mut kept = KEPT.lock().unwrap_or_else(PoisonError::into_inner);
    kept.push((id.to_string(), patch.clone()));
    while kept.len() > 1 && kept.iter().flat_map(|k| k.1.iter()).map(|p| p.bytes()).sum::<usize>() > KEPT_BYTES {
        kept.remove(0);
    }
    Some(patch)
}

fn fit_for(id: &str, patch: &Patch, src: &Rgb32f) -> Option<Arc<Fit>> {
    let key = crate::optics::fingerprint(src);
    let found = |f: &[FitEntry]| f.iter().find(|e| e.0 == key && e.1 == id).map(|e| e.2.clone());
    if let Some(f) = found(&FITS.lock().unwrap_or_else(PoisonError::into_inner)) {
        return f;
    }
    let made = fit(patch, src).map(Arc::new);
    let mut fits = FITS.lock().unwrap_or_else(PoisonError::into_inner);
    fits.push((key, id.to_string(), made.clone()));
    if fits.len() > 256 {
        fits.remove(0);
    }
    made
}

// ---- drawing them

/// A patch of a photo's edit, ready to be drawn on one source of it.
#[derive(Clone, Debug)]
pub struct Placed {
    pub id: String,
    pub opacity: f32,
    patch: Arc<Patch>,
    fit: Option<Arc<Fit>>,
}

impl Placed {
    /// `patch` as it is, on the source it was made on.
    pub fn of(patch: Patch) -> Placed {
        Placed { id: String::new(), opacity: 1.0, patch: Arc::new(patch), fit: None }
    }

    /// `patch` as `src` needs it.
    pub fn on(patch: Patch, src: &Rgb32f) -> Placed {
        Placed { id: String::new(), opacity: 1.0, fit: fit(&patch, src).map(Arc::new), patch: Arc::new(patch) }
    }

    /// What tells one placing from another, for the caches of rendered stages.
    pub(crate) fn key(&self) -> (String, u32, bool) {
        (self.id.clone(), self.opacity.to_bits(), self.fit.is_some())
    }
}

/// The patches of `s` that are here, in the order they were made.
pub fn placed(src: &Rgb32f, s: &DevelopSettings) -> Vec<Placed> {
    s.spots
        .iter()
        .flat_map(|spot| {
            let opacity = if spot.opacity.is_finite() { (spot.opacity / 100.0).clamp(0.0, 1.0) as f32 } else { 0.0 };
            let id = spot.patch.as_deref().unwrap_or_default();
            let pieces = get(id).unwrap_or_default();
            let one = |(i, patch): (usize, &Arc<Patch>)| {
                let id = if i == 0 { id.to_string() } else { format!("{id}/{i}") };
                Placed { fit: fit_for(&id, patch, src), id, opacity, patch: patch.clone() }
            };
            pieces.iter().enumerate().map(one).collect::<Vec<_>>()
        })
        .collect()
}

/// A point of the photo as it is shown turned by `o` → the same point on the photo as its file holds it (0 to 1).
pub fn unturned(o: Orientation, p: Point) -> Point {
    let (flip, turns) = o.to_parts();
    // (undo the clockwise quarter turns, then the flip that came before them)
    let p = match turns {
        1 => Point::new(p.y, 1.0 - p.x),
        2 => Point::new(1.0 - p.x, 1.0 - p.y),
        3 => Point::new(1.0 - p.y, p.x),
        _ => p,
    };
    if flip { Point::new(1.0 - p.x, p.y) } else { p }
}

/// The inverse of [`unturned`].
pub fn turned(o: Orientation, p: Point) -> Point {
    let (flip, turns) = o.to_parts();
    let p = if flip { Point::new(1.0 - p.x, p.y) } else { p };
    match turns {
        1 => Point::new(1.0 - p.y, p.x),
        2 => Point::new(1.0 - p.x, 1.0 - p.y),
        3 => Point::new(p.y, 1.0 - p.x),
        _ => p,
    }
}

/// A patch halved until a pixel of it is about one of the output's: `(pixels, alpha)`.
fn halved(patch: &Patch, times: u32) -> (Rgb32f, Plane) {
    let (mut img, mut alpha) = (patch.pixels.clone(), patch.alpha.clone());
    for _ in 0..times {
        let (w, h) = (img.width.div_ceil(2), img.height.div_ceil(2));
        let mean = |x: usize, y: usize| {
            let at = [(0, 0), (1, 0), (0, 1), (1, 1)].map(|(i, j)| ((2 * x + i).min(img.width - 1), (2 * y + j).min(img.height - 1)));
            let c: [f32; 3] = std::array::from_fn(|c| at.iter().map(|&(x, y)| img.get(x, y)[c]).sum::<f32>() / 4.0);
            (c, at.iter().map(|&(x, y)| alpha.get(x, y)).sum::<f32>() / 4.0)
        };
        let (mut small, mut a) = (Rgb32f::new(w, h), Plane::new(w, h));
        for y in 0..h {
            for x in 0..w {
                let (c, v) = mean(x, y);
                small.set(x, y, c);
                a.set(x, y, v);
            }
        }
        (img, alpha) = (small, a);
    }
    (img, alpha)
}

/// Draw `placed` on `img`, the photo sampled through `frame`: before anything edits it.
/// `px_per_long`: output pixels along the photo's long edge.
pub fn apply(img: &mut Rgb32f, mut transparency: Option<&mut Plane>, placed: &[Placed], frame: &Frame, px_per_long: f64) {
    let (w, h) = (img.width, img.height);
    if placed.is_empty() || w == 0 || h == 0 {
        return;
    }
    let frame = frame.for_mask(true);
    let (to_photo, to_out) = (frame.out_to_mask(w, h), frame.mask_to_out(w, h));
    let gain = frame.warp.as_ref().filter(|g| g.has_gain());
    let (src_w, src_h) = if frame.orient.swaps_axes() { (frame.oh, frame.ow) } else { (frame.ow, frame.oh) };
    for p in placed.iter().filter(|p| p.opacity > 0.0) {
        let r = p.patch.rect;
        // the output it can reach: its border, carried through the crop and the lens corrections
        let mut b = [f64::MAX, f64::MAX, f64::MIN, f64::MIN];
        let mut lost = false;
        for i in 0..=16 {
            let t = f64::from(i) / 16.0;
            let (x, y) = (r[0] + (r[2] - r[0]) * t, r[1] + (r[3] - r[1]) * t);
            for q in [Point::new(x, r[1]), Point::new(x, r[3]), Point::new(r[0], y), Point::new(r[2], y)] {
                match to_out(turned(frame.orient, q)).filter(|q| q.x.is_finite() && q.y.is_finite()) {
                    Some(q) => b = [b[0].min(q.x), b[1].min(q.y), b[2].max(q.x), b[3].max(q.y)],
                    None => lost = true,
                }
            }
        }
        if lost {
            b = [0.0, 0.0, w as f64, h as f64];
        }
        let span = |lo: f64, hi: f64, n: usize| ((lo - 3.0).max(0.0) as usize, ((hi + 3.0).ceil().max(0.0) as usize).min(n));
        let ((x0, x1), (y0, y1)) = (span(b[0], b[2], w), span(b[1], b[3], h));
        if x0 >= x1 || y0 >= y1 {
            continue;
        }
        let k = p.patch.density(src_w, src_h) / px_per_long.max(1e-6);
        let times = if k > 1.5 { (k / 1.5).log2().ceil().min(12.0) as u32 } else { 0 };
        let small;
        let (pixels, alpha) = if times == 0 {
            (&p.patch.pixels, &p.patch.alpha)
        } else {
            small = halved(&p.patch, times);
            (&small.0, &small.1)
        };
        let (pw, ph, around) = (pixels.width as f64, pixels.height as f64, p.patch.around);
        let draw = |x: usize, y: usize| -> Option<([f32; 3], f32)> {
            let shown = to_photo.apply(Point::new(x as f64 + 0.5, y as f64 + 0.5));
            let q = unturned(frame.orient, shown);
            let (u, v) = ((q.x - r[0]) / (r[2] - r[0]), (q.y - r[1]) / (r[3] - r[1]));
            if !(0.0..=1.0).contains(&u) || !(0.0..=1.0).contains(&v) {
                return None;
            }
            let (px, py) = ((u * pw) as f32, (v * ph) as f32);
            let a = crate::geometry::bilinear(alpha, px, py) * p.opacity;
            if a <= 0.0 {
                return None;
            }
            let mut c = pixels.sample_bilinear(px, py);
            if let Some(f) = &p.fit {
                c = f.apply(c, (q.x - around[0]) / (around[2] - around[0]), (q.y - around[1]) / (around[3] - around[1]));
            }
            if let Some(g) = gain {
                let g = g.gain(Point::new(shown.x * frame.ow, shown.y * frame.oh));
                c = c.map(|c| c * g);
            }
            Some((c, a))
        };
        img.data.par_chunks_mut(w).enumerate().skip(y0).take(y1 - y0).for_each(|(y, row)| {
            for x in x0..x1 {
                if let Some((c, a)) = draw(x, y) {
                    row[x] = std::array::from_fn(|i| row[x][i] + (c[i] - row[x][i]) * a);
                }
            }
        });
        if let Some(t) = transparency.as_deref_mut().filter(|t| (t.width, t.height) == (w, h)) {
            for y in y0..y1 {
                for x in x0..x1 {
                    if let Some((_, a)) = draw(x, y) {
                        let was = t.get(x, y);
                        t.set(x, y, was + (1.0 - was) * a);
                    }
                }
            }
        }
    }
}

/// [`apply`] for a planned render.
pub(crate) fn apply_plan(img: &mut Rgb32f, alpha: Option<&mut Plane>, p: &Plan<'_>) {
    apply(img, alpha, &p.removals, &p.frame, p.px_per_long);
}

#[cfg(test)]
mod tests;
