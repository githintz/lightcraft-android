//! Pictures and masks as grids over a part of a photo.

/// Values on `width` × `height` places.
#[derive(Clone, Debug)]
pub struct Plane {
    pub width: usize,
    pub height: usize,
    pub data: Vec<f32>,
}

impl Plane {
    pub fn new(width: usize, height: usize) -> Plane {
        Plane { width, height, data: vec![0.0; width * height] }
    }

    /// Between the places, `x` and `y` counted from the first one's middle; the border goes on outside.
    pub fn at(&self, x: f64, y: f64) -> f32 {
        let (x, y) = (x.clamp(0.0, (self.width - 1) as f64), y.clamp(0.0, (self.height - 1) as f64));
        let (x0, y0) = (x as usize, y as usize);
        let (x1, y1) = ((x0 + 1).min(self.width - 1), (y0 + 1).min(self.height - 1));
        let (tx, ty) = ((x - x0 as f64) as f32, (y - y0 as f64) as f32);
        let row = |y: usize| self.data[y * self.width + x0] * (1.0 - tx) + self.data[y * self.width + x1] * tx;
        row(y0) * (1.0 - ty) + row(y1) * ty
    }

    pub fn map(mut self, f: impl Fn(f32) -> f32) -> Plane {
        self.data.iter_mut().for_each(|v| *v = f(*v));
        self
    }

    /// With each place of `o`, which is as large.
    pub fn with(mut self, o: &Plane, f: impl Fn(f32, f32) -> f32) -> Plane {
        self.data.iter_mut().zip(&o.data).for_each(|(a, b)| *a = f(*a, *b));
        self
    }

    pub fn sum(&self) -> f32 {
        self.data.iter().sum()
    }

    /// The mean of the `2r + 1` places around each, both ways; the border goes on outside.
    fn boxed(&self, r: usize) -> Plane {
        let (w, h) = (self.width, self.height);
        let n = (2 * r + 1) as f64;
        // along the rows, then along the columns of that
        let lines = |src: &[f32], len: usize, count: usize, out: &mut dyn FnMut(usize, usize, f32)| {
            for l in 0..count {
                let get = |i: isize| f64::from(src[l * len + i.clamp(0, len as isize - 1) as usize]);
                let r = r as isize;
                let mut s: f64 = (-r..=r).map(get).sum();
                for i in 0..len as isize {
                    out(l, i as usize, (s / n) as f32);
                    s += get(i + r + 1) - get(i - r);
                }
            }
        };
        let mut across = vec![0.0; w * h];
        lines(&self.data, w, h, &mut |y, x, v| across[x * h + y] = v);
        let mut out = Plane::new(w, h);
        lines(&across, h, w, &mut |x, y, v| out.data[y * w + x] = v);
        out
    }

    /// Softened by about `sigma` places.
    pub fn blur(&self, sigma: f64) -> Plane {
        // three boxes are close to a bell
        let r = ((sigma * sigma * 12.0 / 3.0 + 1.0).sqrt() / 2.0 - 0.5).round() as usize;
        if r == 0 { self.clone() } else { self.boxed(r).boxed(r).boxed(r) }
    }

    /// Its edges put on those of `guide` (a guided filter over `2r + 1` places), then made steeper.
    pub fn on_edges(&self, guide: &Plane, r: usize, eps: f32) -> Plane {
        let mg = guide.boxed(r);
        let mp = self.boxed(r);
        let gp = self.clone().with(guide, |a, b| a * b).boxed(r);
        let gg = guide.clone().map(|v| v * v).boxed(r);
        let mut a = gp;
        for (i, v) in a.data.iter_mut().enumerate() {
            let m = mg.data[i];
            *v = (*v - m * mp.data[i]) / ((gg.data[i] - m * m).max(0.0) + eps);
        }
        let mut b = mp;
        for (i, v) in b.data.iter_mut().enumerate() {
            *v -= a.data[i] * mg.data[i];
        }
        let (a, b) = (a.boxed(r), b.boxed(r));
        let mut out = b;
        for (i, v) in out.data.iter_mut().enumerate() {
            *v = ((a.data[i] * guide.data[i] + *v - 0.12) / 0.76).clamp(0.0, 1.0);
        }
        out
    }
}

/// A part of the photo, in the picture's pixels, as `width` × `height` square places.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Window {
    pub x: f64,
    pub y: f64,
    /// How many pixels wide a place is.
    pub scale: f64,
    pub width: usize,
    pub height: usize,
}

impl Window {
    /// Over `[left, top, right, bottom]`, with at most `most` places along its longer side, and no
    /// more than `finest` for a pixel.
    pub fn over(r: [f64; 4], most: usize, finest: f64) -> Window {
        let (w, h) = ((r[2] - r[0]).max(1.0), (r[3] - r[1]).max(1.0));
        let scale = (w.max(h) / most as f64).max(1.0 / finest);
        Window { x: r[0], y: r[1], scale, width: (w / scale).ceil().max(1.0) as usize, height: (h / scale).ceil().max(1.0) as usize }
    }

    /// The pixel at the middle of a place.
    pub fn pixel(&self, x: usize, y: usize) -> (f64, f64) {
        (self.x + (x as f64 + 0.5) * self.scale, self.y + (y as f64 + 0.5) * self.scale)
    }

    /// Where a pixel is, counted from the first place's middle.
    pub fn place(&self, p: (f64, f64)) -> (f64, f64) {
        ((p.0 - self.x) / self.scale - 0.5, (p.1 - self.y) / self.scale - 0.5)
    }

    pub fn rect(&self) -> [f64; 4] {
        [self.x, self.y, self.x + self.width as f64 * self.scale, self.y + self.height as f64 * self.scale]
    }

    pub fn plane(&self, f: impl Fn(f64, f64) -> f32) -> Plane {
        let mut out = Plane::new(self.width, self.height);
        for (i, v) in out.data.iter_mut().enumerate() {
            let (x, y) = self.pixel(i % self.width, i / self.width);
            *v = f(x, y);
        }
        out
    }
}

/// A photo, display sRGB, 4 bytes a pixel.
pub struct Photo {
    pub width: usize,
    pub height: usize,
    pub rgba: Vec<u8>,
}

impl Photo {
    fn pixel(&self, x: isize, y: isize) -> [f32; 3] {
        // (nothing outside: black, as the models were tried)
        if x < 0 || y < 0 || x as usize >= self.width || y as usize >= self.height {
            return [0.0; 3];
        }
        let o = (y as usize * self.width + x as usize) * 4;
        [f32::from(self.rgba[o]), f32::from(self.rgba[o + 1]), f32::from(self.rgba[o + 2])]
    }

    fn between(&self, x: f64, y: f64) -> [f32; 3] {
        let (x, y) = (x - 0.5, y - 0.5);
        let (x0, y0) = (x.floor(), y.floor());
        let (tx, ty) = ((x - x0) as f32, (y - y0) as f32);
        let (x0, y0) = (x0 as isize, y0 as isize);
        let (a, b, c, d) = (self.pixel(x0, y0), self.pixel(x0 + 1, y0), self.pixel(x0, y0 + 1), self.pixel(x0 + 1, y0 + 1));
        std::array::from_fn(|i| (a[i] * (1.0 - tx) + b[i] * tx) * (1.0 - ty) + (c[i] * (1.0 - tx) + d[i] * tx) * ty)
    }

    /// `width` × `height` places of the photo, 0 to 255: `to` says which pixel the middle of a place is
    /// (in places from the top left), `size` how many pixels wide one is.
    pub fn look(&self, width: usize, height: usize, size: f64, to: impl Fn(f64, f64) -> (f64, f64)) -> Vec<[f32; 3]> {
        // (a place larger than a pixel is the mean of all of it)
        let k = size.ceil().clamp(1.0, 16.0) as usize;
        let n = (k * k) as f32;
        let mut out = Vec::with_capacity(width * height);
        for y in 0..height {
            for x in 0..width {
                let mut s = [0.0f32; 3];
                for j in 0..k {
                    for i in 0..k {
                        let (u, v) = to(x as f64 + (i as f64 + 0.5) / k as f64, y as f64 + (j as f64 + 0.5) / k as f64);
                        let c = self.between(u, v);
                        for (s, c) in s.iter_mut().zip(c) {
                            *s += c;
                        }
                    }
                }
                out.push(s.map(|v| v / n));
            }
        }
        out
    }

    pub fn window(&self, w: &Window) -> Vec<[f32; 3]> {
        self.look(w.width, w.height, w.scale, |x, y| (w.x + x * w.scale, w.y + y * w.scale))
    }
}

/// How much of each place of `w` is inside the closed line through `points` (in pixels).
pub fn inside(w: &Window, points: &[(f64, f64)]) -> Plane {
    const SUB: usize = 4;
    let mut out = Plane::new(w.width, w.height);
    let p: Vec<(f64, f64)> = points.iter().map(|p| ((p.0 - w.x) / w.scale * SUB as f64, (p.1 - w.y) / w.scale * SUB as f64)).collect();
    let (top, low) = p.iter().fold((f64::MAX, f64::MIN), |(a, b), p| (a.min(p.1), b.max(p.1)));
    let mut cuts: Vec<f64> = Vec::new();
    for row in (top.max(0.0) as usize)..(low.max(0.0).ceil() as usize).min(w.height * SUB) {
        let y = row as f64 + 0.5;
        cuts.clear();
        for (i, a) in p.iter().enumerate() {
            let b = p[(i + 1) % p.len()];
            if (a.1 <= y) != (b.1 <= y) {
                cuts.push(a.0 + (y - a.1) / (b.1 - a.1) * (b.0 - a.0));
            }
        }
        cuts.sort_by(f64::total_cmp);
        for c in cuts.as_chunks::<2>().0 {
            let (from, to) = ((c[0] - 0.5).ceil().max(0.0) as usize, (c[1] - 0.5).ceil().clamp(0.0, (w.width * SUB) as f64) as usize);
            for x in from..to {
                out.data[row / SUB * w.width + x / SUB] += 1.0 / (SUB * SUB) as f32;
            }
        }
    }
    out
}

/// A smooth closed line through `points`.
pub fn smooth(points: &[(f64, f64)]) -> Vec<(f64, f64)> {
    let n = points.len();
    let mut out = Vec::with_capacity(n * 6);
    for i in 0..n {
        let (a, b, c, d) = (points[(i + n - 1) % n], points[i], points[(i + 1) % n], points[(i + 2) % n]);
        for k in 0..6 {
            let t = f64::from(k) / 6.0;
            let f = |a: f64, b: f64, c: f64, d: f64| 0.5 * (2.0 * b + (c - a) * t + (2.0 * a - 5.0 * b + 4.0 * c - d) * t * t + (3.0 * b - a - 3.0 * c + d) * t * t * t);
            out.push((f(a.0, b.0, c.0, d.0), f(a.1, b.1, c.1, d.1)));
        }
    }
    out
}

/// 0 below `lo`, 1 above `hi`, and straight between.
pub fn ramp(lo: f32, hi: f32, v: f32) -> f32 {
    ((v - lo) / (hi - lo)).clamp(0.0, 1.0)
}

/// From 0 to 1 around 0, over a few places.
pub fn soft(d: f64) -> f32 {
    (1.0 / (1.0 + (-d / 2.0).exp())) as f32
}
