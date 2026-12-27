//! Taking a line out of the sky without a model: the sky on both sides of it carried across, with
//! its own grain. Done along the line in pieces, so that a wire across the whole photo keeps the
//! photo's own resolution.

use lightcraft_pipeline::removal::Patch;
use lightcraft_raster::Rgb32f;

use super::{Canvas, Cutter, Look, Reach, Selection, median, piece, wider};

/// Which "attempt" ([`Patch::attempt`]) a sky carried across is: it needs no model.
pub const BLENDED: usize = 1 << 20;
/// Longest piece, and how far neighbours lie over each other, in pixels of the photo.
const PIECE: f64 = 1000.0;
const OVER: usize = 6;
/// How far a line's piece reaches into the next line's, in pixels: more than what is drawn takes to fade out.
const SEAM: f32 = 5.0;
/// Most pieces of one line.
const MOST: usize = 24;

/// Red, green, blue and how much is known, halved again and again.
type Level = (usize, usize, Vec<[f32; 4]>);

/// `img` smoothed over about 4 pixels, from the places `known` holds, and carried smoothly over the others.
fn smooth(img: &Rgb32f, known: &[bool]) -> Rgb32f {
    let (w, h) = (img.width, img.height);
    let first: Vec<[f32; 4]> = img.data.iter().zip(known).map(|(p, k)| if *k { [p[0], p[1], p[2], 1.0] } else { [0.0; 4] }).collect();
    let mut levels: Vec<Level> = vec![(w, h, first)];
    while let Some((w, h, l)) = levels.last().filter(|l| l.0.max(l.1) > 1) {
        let (nw, nh) = (w.div_ceil(2), h.div_ceil(2));
        let next = (0..nw * nh)
            .map(|i| {
                let (x, y) = (i % nw * 2, i / nw * 2);
                let mut s = [0.0f32; 4];
                for (px, py) in [(x, y), (x + 1, y), (x, y + 1), (x + 1, y + 1)].into_iter().filter(|(px, py)| px < w && py < h) {
                    let p = l[py * w + px];
                    (0..3).for_each(|c| s[c] += p[c] * p[3]);
                    s[3] += p[3];
                }
                if s[3] > 0.0 { [s[0] / s[3], s[1] / s[3], s[2] / s[3], s[3].min(4.0) / 4.0] } else { [0.0; 4] }
            })
            .collect();
        levels.push((nw, nh, next));
    }
    // (what a level knows little about comes from the coarser one)
    let mut now = levels.pop();
    while levels.len() > 2 {
        let (Some((cw, ch, coarse)), Some((w, h, mut l))) = (now.take(), levels.pop()) else { break };
        for (i, p) in l.iter_mut().enumerate() {
            let k = p[3].min(1.0);
            if k < 1.0 {
                let c = between(&coarse, cw, ch, (i % w) as f32 / 2.0 - 0.25, (i / w) as f32 / 2.0 - 0.25);
                *p = [p[0] * k + c[0] * (1.0 - k), p[1] * k + c[1] * (1.0 - k), p[2] * k + c[2] * (1.0 - k), 1.0];
            }
        }
        now = Some((w, h, l));
    }
    let Some((cw, ch, coarse)) = now else { return img.clone() };
    let by = 1.0 / (w as f32 / cw as f32).round().max(1.0);
    Rgb32f::from_fn(w, h, |x, y| {
        let c = between(&coarse, cw, ch, (x as f32 + 0.5) * by - 0.5, (y as f32 + 0.5) * by - 0.5);
        [c[0], c[1], c[2]]
    })
}

fn between(l: &[[f32; 4]], w: usize, h: usize, x: f32, y: f32) -> [f32; 4] {
    let (x, y) = (x.clamp(0.0, (w - 1) as f32), y.clamp(0.0, (h - 1) as f32));
    let (x0, y0) = (x as usize, y as usize);
    let (x1, y1, tx, ty) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1), x - x0 as f32, y - y0 as f32);
    std::array::from_fn(|c| {
        let g = |x: usize, y: usize| l[y * w + x][c];
        (g(x0, y0) * (1.0 - tx) + g(x1, y0) * tx) * (1.0 - ty) + (g(x0, y1) * (1.0 - tx) + g(x1, y1) * tx) * ty
    })
}

/// Which places of `img` are the sky beside `hole`: about as bright as it is there all along the
/// line, so no mast, no branch and no roof. `free`: neither in the hole nor in another one.
fn sky_beside(img: &Rgb32f, hole: &[bool], free: &[bool], reach: f32) -> Vec<bool> {
    let (w, h) = (img.width, img.height);
    let light: Vec<f32> = img.data.iter().map(|p| (p[0] + p[1] + p[2]) / 3.0).collect();
    let near = wider(hole, w, h, reach);
    const TILE: usize = 48;
    let (tw, th) = (w.div_ceil(TILE), h.div_ceil(TILE));
    let mut all: Vec<f32> = light.iter().zip(&near).zip(free).filter(|((_, n), f)| **n && **f).map(|((l, _), _)| *l).collect();
    let Some(whole) = median(&mut all) else { return free.to_vec() };
    // how bright the sky is by place: the middle one of what is beside the line in the tiles around
    let tile = |tx: usize, ty: usize| {
        let mut v = Vec::new();
        for y in ty.saturating_sub(1) * TILE..((ty + 2) * TILE).min(h) {
            for x in (tx.saturating_sub(1) * TILE..((tx + 2) * TILE).min(w)).step_by(2) {
                let i = y * w + x;
                if near[i] && free[i] {
                    v.push(light[i]);
                }
            }
        }
        let n = v.len();
        median(&mut v).filter(|m| n > 60 && (m - whole).abs() < 0.2).unwrap_or(whole)
    };
    let tiles: Vec<f32> = (0..tw * th).map(|i| tile(i % tw, i / tw)).collect();
    let odd: Vec<bool> = (0..w * h).map(|i| free[i] && (light[i] - tiles[i / w / TILE * tw + i % w / TILE]).abs() > 0.09).collect();
    // (and its soft edge)
    let odd = wider(&odd, w, h, 1.5);
    (0..w * h).map(|i| free[i] && !odd[i]).collect()
}

/// The places of `hole` that have (nearly) nothing `odd` around them, within `reach` pixels of the
/// `free` ones nearest to them.
fn in_sky(hole: &[bool], free: &[bool], odd: &[bool], w: usize, h: usize, reach: usize) -> Vec<bool> {
    // (sums over rectangles from their corners)
    let sums = |on: &dyn Fn(usize) -> bool| {
        let mut s = vec![0u32; (w + 1) * (h + 1)];
        for y in 0..h {
            let mut row = 0;
            for x in 0..w {
                row += u32::from(on(y * w + x));
                s[(y + 1) * (w + 1) + x + 1] = s[y * (w + 1) + x + 1] + row;
            }
        }
        s
    };
    let (odd, known) = (sums(&|i| odd[i]), sums(&|i| free[i]));
    let count = |s: &[u32], x: usize, y: usize, r: usize| {
        let (x0, y0, x1, y1) = (x.saturating_sub(r), y.saturating_sub(r), (x + r + 1).min(w), (y + r + 1).min(h));
        (s[y1 * (w + 1) + x1] + s[y0 * (w + 1) + x0] - s[y0 * (w + 1) + x1] - s[y1 * (w + 1) + x0]) as f32
    };
    (0..w * h)
        .map(|i| {
            let (x, y) = (i % w, i / w);
            if !hole[i] {
                return false;
            }
            let mut r = reach + 4;
            // (as far as there is something beside the line)
            while count(&known, x, y, r) < 12.0 && r < 200 {
                r += r / 2;
            }
            count(&odd, x, y, r) <= 0.2 * count(&known, x, y, r)
        })
        .collect()
}

/// The connected parts of `on`, each with how far it goes at its longest; those at the edge of the
/// picture go on outside of it.
fn parts(on: &[bool], w: usize, h: usize) -> Vec<(Vec<usize>, usize)> {
    let mut left = on.to_vec();
    let mut out = Vec::new();
    for from in 0..w * h {
        if !std::mem::take(&mut left[from]) {
            continue;
        }
        let (mut part, mut at) = (vec![from], 0);
        let mut b = [w, h, 0, 0];
        while let Some(&i) = part.get(at) {
            at += 1;
            let (x, y) = (i % w, i / w);
            b = [b[0].min(x), b[1].min(y), b[2].max(x), b[3].max(y)];
            for ny in y.saturating_sub(1)..(y + 2).min(h) {
                for nx in x.saturating_sub(1)..(x + 2).min(w) {
                    if std::mem::take(&mut left[ny * w + nx]) {
                        part.push(ny * w + nx);
                    }
                }
            }
        }
        let edge = b[0] == 0 || b[1] == 0 || b[2] + 1 == w || b[3] + 1 == h;
        out.push((part, if edge { usize::MAX } else { (b[2] - b[0]).max(b[3] - b[1]) + 1 }));
    }
    out
}

/// Crumbs around the lines aren't something in front of the sky: the soft edge of what goes, where
/// lines cross, and specks of sky shut in between them. They are left out of `odd` (what isn't sky),
/// and go too where they lie beside `own`.
fn crumbs(own: &mut [bool], odd: &mut [bool], free: &[bool], w: usize, h: usize, small: usize) {
    let near = wider(own, w, h, 3.0);
    let mut gone = vec![false; w * h];
    for (part, _) in parts(odd, w, h).into_iter().filter(|p| p.1 <= small) {
        let go = part.iter().any(|i| near[*i]);
        for i in part {
            odd[i] = false;
            gone[i] = go;
        }
    }
    for (part, _) in parts(free, w, h).into_iter().filter(|p| p.1 <= small) {
        if part.iter().any(|i| near[*i]) && !part.iter().any(|i| odd[*i]) {
            part.into_iter().for_each(|i| gone[i] = true);
        }
    }
    if gone.contains(&true) {
        // (what is drawn fades into the photo over its outermost pixels)
        own.iter_mut().zip(wider(&gone, w, h, 4.0)).for_each(|(o, g)| *o |= g);
    }
}

impl Cutter<'_> {
    /// Thing `t`, a line in front of the sky, taken out: along it, piece by piece. `others`: what else goes, and whether that is a line in front of the sky as well.
    pub(super) fn blended(&self, t: &Selection, g: &Reach, others: &[(&Selection, bool)]) -> Vec<Patch> {
        let flat = g.b[2] - g.b[0] >= g.b[3] - g.b[1];
        let (lo, hi) = if flat { (g.b[0], g.b[2]) } else { (g.b[1], g.b[3]) };
        let n = (((hi - lo) / PIECE).ceil() as usize).clamp(1, MOST);
        let outline = self.outline(t);
        let margin = (g.thick * 2.5).max(40.0);
        let (sw, sh) = (self.src.width as f64, self.src.height as f64);
        let mut out = Vec::new();
        for i in 0..n {
            let (a, b) = (lo + (hi - lo) * i as f64 / n as f64, lo + (hi - lo) * (i + 1) as f64 / n as f64);
            // how far it goes across, in this piece of it (the outline is read a little further: it has gaps)
            let step = 2.0 * sw.max(sh) / t.width.max(t.height) as f64 + OVER as f64;
            let across = outline.iter().map(|p| if flat { *p } else { (p.1, p.0) }).filter(|p| p.0 >= a - step && p.0 <= b + step).map(|p| p.1);
            let (c, d) = across.fold((f64::MAX, f64::MIN), |r, v| (r.0.min(v), r.1.max(v)));
            if c > d {
                continue;
            }
            let along = (a - margin, b + margin);
            let across = (c - margin, d + margin);
            let (xs, ys) = if flat { (along, across) } else { (across, along) };
            let span = |(a, b): (f64, f64), n: f64| (a.max(0.0) as usize, b.ceil().min(n).max(0.0) as usize);
            let ((x0, x1), (y0, y1)) = (span(xs, sw), span(ys, sh));
            if x1 < x0 + 8 || y1 < y0 + 8 {
                continue;
            }
            let area = [x0 as f64 / sw, y0 as f64 / sh, x1 as f64 / sw, y1 as f64 / sh];
            let mut c = Canvas::over(area, piece(self.src, [x0, y0, x1, y1], 1.0), 1.0, sw.max(sh));
            c.draw(&self.before);
            let (w, h) = c.size();
            let mut own = wider(&self.on_canvas(&c, t), w, h, 1.0);
            let mut taken = own.clone();
            let beside = wider(&own, w, h, SEAM);
            for (o, sky) in others {
                for (i, on) in self.on_canvas(&c, o).into_iter().enumerate().filter(|(_, on)| *on) {
                    taken[i] |= on;
                    // (where two lines meet each fades out: without this the photo would show through between them)
                    own[i] |= *sky && beside[i];
                }
            }
            let taken = wider(&taken, w, h, 1.0);
            let free: Vec<bool> = taken.iter().map(|t| !t).collect();
            c.look = Look::of(&c.img, &taken);
            let look = c.look;
            c.img.data.iter_mut().for_each(|p| *p = look.show(*p));
            let thick = g.thick as f32;
            let sky = sky_beside(&c.img, &own, &free, (thick * 1.5).clamp(12.0, 60.0));
            // what is in front of the sky there (a mast, a roof's edge) keeps its piece of the line
            let mut odd: Vec<bool> = free.iter().zip(&sky).map(|(f, s)| *f && !s).collect();
            crumbs(&mut own, &mut odd, &free, w, h, (thick * 2.0) as usize + 8);
            let own = in_sky(&own, &free, &odd, w, h, (thick / 2.0) as usize);
            let even = smooth(&c.img, &sky);
            carry(&mut c.img, &even, &own, &sky, thick);
            c.hole = own;
            // only this piece, and a little of its neighbours
            let (from, to) = if flat { (a - x0 as f64, b - x0 as f64) } else { (a - y0 as f64, b - y0 as f64) };
            let (from, to) = ((from.max(0.0) as usize).saturating_sub(if i > 0 { OVER } else { 4 }), to.ceil() as usize + if i + 1 < n { OVER } else { 4 });
            let within = if flat { [from, 0, to.min(w), h] } else { [0, from, w, to.min(h)] };
            c.remember_around(self.src, within);
            out.extend(c.keep_within(BLENDED, within));
        }
        out
    }
}

/// Fill `hole` of `img` with `even` and the grain of the `sky` nearby.
fn carry(img: &mut Rgb32f, even: &Rgb32f, hole: &[bool], sky: &[bool], thick: f32) {
    const TILE: usize = 24;
    let (w, h) = (img.width as isize, img.height as isize);
    let photo = img.clone();
    let mut state = 0x9e37_79b9_7f4a_7c15u64;
    let mut random = |n: isize| {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        (state % (2 * n + 1).max(1) as u64) as isize - n
    };
    let far = (thick * 3.0) as isize + 24;
    for ty in (0..img.height).step_by(TILE) {
        for tx in (0..img.width).step_by(TILE) {
            let places: Vec<(isize, isize)> = (ty..(ty + TILE).min(img.height))
                .flat_map(|y| (tx..(tx + TILE).min(img.width)).map(move |x| (x, y)))
                .filter(|(x, y)| hole[y * img.width + x])
                .map(|(x, y)| (x as isize, y as isize))
                .collect();
            if places.is_empty() {
                continue;
            }
            // a stretch of sky of the same shape nearby
            let at = |x: isize, y: isize| (x >= 0 && y >= 0 && x < w && y < h && sky[(y * w + x) as usize]).then_some((y * w + x) as usize);
            let mut best = (0usize, 0isize, 0isize);
            for _ in 0..40 {
                let (dx, dy) = (random(far), random(far));
                let n = places.iter().filter(|(x, y)| at(x + dx, y + dy).is_some()).count();
                if n > best.0 {
                    best = (n, dx, dy);
                }
                if n == places.len() {
                    break;
                }
            }
            for (x, y) in &places {
                let i = (y * w + x) as usize;
                let grain = at(x + best.1, y + best.2).map_or([0.0; 3], |j| std::array::from_fn(|c| photo.data[j][c] - even.data[j][c]));
                img.data[i] = std::array::from_fn(|c| even.data[i][c] + grain[c].clamp(-0.08, 0.08));
            }
        }
    }
}
