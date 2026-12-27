//! Which of somebody's skin and clothes is where: arms, hands, legs, neck, top, trousers, shoes.

use super::Part;
use super::grid::{Plane, Window, soft};

type At = (f64, f64);

/// The joints of a body, as COCO counts them, in the photo's pixels.
pub struct Joints {
    at: [At; 17],
    sure: [f32; 17],
}

const EYE_OR_NOSE: std::ops::Range<usize> = 0..5;
const SHOULDER: usize = 5;
const ELBOW: usize = 7;
const WRIST: usize = 9;
const HIP: usize = 11;
const KNEE: usize = 13;
const ANKLE: usize = 15;
/// Below this a joint isn't on the photo.
const SURE: f32 = 0.3;

fn between(a: At, b: At, k: f64) -> At {
    (a.0 + (b.0 - a.0) * k, a.1 + (b.1 - a.1) * k)
}

fn far(a: At, b: At) -> f64 {
    (a.0 - b.0).hypot(a.1 - b.1)
}

/// From `p` to the line between `a` and `b`.
fn off(p: At, a: At, b: At) -> f64 {
    let d = (b.0 - a.0, b.1 - a.1);
    let t = (((p.0 - a.0) * d.0 + (p.1 - a.1) * d.1) / (d.0 * d.0 + d.1 * d.1).max(1e-9)).clamp(0.0, 1.0);
    far(p, between(a, b, t))
}

impl Joints {
    pub const COUNT: usize = 17;
    pub const WIDTH: usize = 192;
    pub const HEIGHT: usize = 256;

    /// What the model sees of somebody in `r`: a quarter more, as high as it is wide by 4 to 3.
    pub fn square(r: [f64; 4]) -> [f64; 4] {
        let (cx, cy) = ((r[0] + r[2]) / 2.0, (r[1] + r[3]) / 2.0);
        let (w, h) = ((r[2] - r[0]) * 1.25, (r[3] - r[1]) * 1.25);
        let w = w.max(h * 0.75);
        [cx - w / 2.0, cy - w / 1.5, cx + w / 2.0, cy + w / 1.5]
    }

    /// Its answer: for each joint how likely each half pixel is, across and down.
    pub fn read(r: [f64; 4], across: &[f32], down: &[f32]) -> Joints {
        let q = Joints::square(r);
        let top = |v: &[f32], n: usize, j: usize| v[j * n..(j + 1) * n].iter().copied().enumerate().fold((0, f32::MIN), |a, b| if b.1 > a.1 { b } else { a });
        let (mut at, mut sure) = ([(0.0, 0.0); 17], [0.0; 17]);
        for j in 0..Joints::COUNT {
            let (x, a) = top(across, Joints::WIDTH * 2, j);
            let (y, b) = top(down, Joints::HEIGHT * 2, j);
            at[j] = (q[0] + x as f64 / (Joints::WIDTH * 2) as f64 * (q[2] - q[0]), q[1] + y as f64 / (Joints::HEIGHT * 2) as f64 * (q[3] - q[1]));
            sure[j] = a.min(b);
        }
        Joints { at, sure }
    }

    fn get(&self, j: usize) -> Option<At> {
        (self.sure[j] >= SURE).then(|| self.at[j])
    }

    /// The middle of the left and the right one, or the one there is.
    fn pair(&self, j: usize) -> Option<At> {
        match (self.get(j), self.get(j + 1)) {
            (Some(a), Some(b)) => Some(between(a, b, 0.5)),
            (a, b) => a.or(b),
        }
    }

    /// The middle of eyes, ears and nose, and how far apart they are.
    pub fn head(&self) -> Option<(At, f64)> {
        let on: Vec<At> = EYE_OR_NOSE.filter_map(|j| self.get(j)).collect();
        if on.len() < 2 {
            return None;
        }
        let c = on.iter().fold((0.0, 0.0), |a, b| (a.0 + b.0 / on.len() as f64, a.1 + b.1 / on.len() as f64));
        let span = on.iter().map(|p| far(*p, c)).fold(0.0, f64::max) * 2.0;
        Some((c, span))
    }

    /// From the shoulders to the hips.
    fn torso(&self) -> Option<(At, At, f64)> {
        let (s, h) = (self.pair(SHOULDER)?, self.pair(HIP)?);
        Some((s, h, far(s, h)))
    }

    /// Where a closer look helps: the middle of a square and half its side.
    pub fn closer(&self) -> Vec<(At, f64)> {
        let Some((s, _, long)) = self.torso() else { return Vec::new() };
        [Some(s), self.pair(KNEE), self.pair(ANKLE)].into_iter().flatten().map(|c| (c, long * 1.05)).collect()
    }
}

pub struct Body;

impl Body {
    /// `clothes` with what is missing of them: the `outline`'s places from the shoulders down that are none of `others`.
    pub fn filled(joints: Option<&Joints>, w: &Window, clothes: Plane, outline: &Plane, others: &[&Plane]) -> Plane {
        // (where the hips aren't on the photo: down is away from the head)
        let upper = |j: &Joints| {
            let (s, (head, _)) = (j.pair(SHOULDER)?, j.head()?);
            Some((s, between(head, s, 3.0), far(head, s) * 2.0))
        };
        let Some((s, h, long)) = joints.and_then(|j| j.torso().or_else(|| upper(j))) else { return clothes };
        // (somebody of whom hardly anything could be told apart stays so)
        if clothes.sum() < outline.sum() * 0.2 {
            return clothes;
        }
        let (s, h, long) = (w.place(s), w.place(h), long / w.scale);
        let mut out = clothes;
        for i in 0..out.data.len() {
            let (x, y) = ((i % w.width) as f64, (i / w.width) as f64);
            let down = ((x - s.0) * (h.0 - s.0) + (y - s.1) * (h.1 - s.1)) / long.max(1e-6);
            let other = others.iter().map(|o| o.data[i]).fold(0.0, f32::max);
            out.data[i] = out.data[i].max(outline.data[i] * (1.0 - (other * 1.6).min(1.0)) * soft(down - long * 0.06));
        }
        out
    }

    /// `skin` (without the face's), `clothes` and what else is `worn`, on the places of `w`, cut into
    /// parts; `own`: how much of each place is somebody's at all.
    pub fn parts(joints: Option<&Joints>, w: &Window, skin: &Plane, clothes: &Plane, worn: &Plane, own: &Plane) -> Vec<(Part, Plane)> {
        // all in places from here on
        let at = |j: usize| joints?.get(j).map(|p| w.place(p));
        let pair = |j: usize| joints?.pair(j).map(|p| w.place(p));
        let lines = |of: &[(usize, usize)]| of.iter().flat_map(|(a, b)| [(*a, *b), (a + 1, b + 1)]).filter_map(|(a, b)| Some((at(a)?, at(b)?))).collect::<Vec<(At, At)>>();
        let near = |l: &[(At, At)], p: At| l.iter().map(|(a, b)| off(p, *a, *b)).fold(1e6, f64::min);
        let arms = lines(&[(SHOULDER, ELBOW), (ELBOW, WRIST)]);
        let legs = lines(&[(HIP, KNEE), (KNEE, ANKLE)]);
        let (shoulders, hips) = (pair(SHOULDER), pair(HIP));
        let head = joints.and_then(Joints::head).map(|h| w.place(h.0));
        let torso: Vec<(At, At)> = shoulders.zip(hips).into_iter().collect();
        // from the head to where a collar ends
        let neck: Vec<(At, At)> = shoulders.map(|s| (head.unwrap_or(s), hips.map_or(s, |h| between(s, h, 0.35)))).into_iter().collect();
        let long = shoulders.zip(hips).map_or(0.0, |(a, b)| far(a, b));

        // a hand goes on from the wrist as the forearm came
        let hands: Vec<(At, f64)> = (0..2)
            .filter_map(|s| {
                let (e, h) = (at(ELBOW + s), at(WRIST + s)?);
                let arm = e.map_or(0.0, |e| far(e, h)).max(long * 0.45);
                (arm > 0.0).then(|| (e.map_or(h, |e| between(e, h, 1.33)), arm * 0.48))
            })
            .collect();
        // a shoe is what comes after the ankle, but only where the body does end there: an ankle found
        // halfway down a leg would cut the leg
        let shins = lines(&[(KNEE, ANKLE)]);
        let shoes: Vec<(At, At, f64)> = (0..2)
            .filter_map(|s| {
                let (k, a) = (at(KNEE + s)?, at(ANKLE + s)?);
                let shank = far(k, a);
                if shank < 6.0 {
                    return None;
                }
                let v = ((a.0 - k.0) / shank, (a.1 - k.1) / shank);
                // a foot may point to either side of the leg: what is left of the body beyond the ankle
                let beyond = |d: f64| (-3..=3).any(|i| { let q = (a.0 + v.0 * d - v.1 * d * 0.33 * f64::from(i), a.1 + v.1 * d + v.0 * d * 0.33 * f64::from(i)); own.at(q.0, q.1) > 0.5 && q.0 >= 0.0 && q.1 >= 0.0 && q.0 < w.width as f64 && q.1 < w.height as f64 });
                (!beyond(shank * 0.62)).then_some((a, v, shank))
            })
            .collect();

        // (not the other leg, in front of this foot)
        let other = |p: At, ankle: At, shank: f64| shins.iter().filter(|(_, b)| far(*b, ankle) > 1.0).map(|(a, b)| soft(off(p, *a, *b) - shank * 0.16)).fold(1.0, f32::min);
        let mut out: Vec<(Part, Plane)> = [Part::Neck, Part::Arms, Part::Hands, Part::Legs, Part::Top, Part::Trousers, Part::Shoes].map(|p| (p, Plane::new(w.width, w.height))).into();
        for i in 0..skin.data.len() {
            let (s, c) = (skin.data[i], clothes.data[i]);
            let c_or_worn = c.max(worn.data[i]);
            if s <= 0.0 && c_or_worn <= 0.0 {
                continue;
            }
            let p = ((i % w.width) as f64, (i / w.width) as f64);
            let (arm, leg, collar) = (near(&arms, p), near(&legs, p), near(&neck, p));
            // (an arm in front of the body is an arm; what is at the neck isn't one)
            let body = (collar * 1.5).min(near(&torso, p) + long * 0.15);
            let hand = hands.iter().map(|(h, r)| (r, far(p, *h))).map(|(r, d)| soft(r - d) * soft(collar * 2.0 + long * 0.1 - d)).fold(0.0, f32::max);
            let is_leg = if legs.is_empty() { 0.0 } else { soft(arm.min(body) - leg) };
            let is_arm = if arms.is_empty() { 0.0 } else { soft(body - arm) };
            // how far down the body: 1 at the hips
            let down = shoulders.zip(hips).map(|(a, b)| ((p.0 - a.0) * (b.0 - a.0) + (p.1 - a.1) * (b.1 - a.1)) / (long * long).max(1e-9));
            let low = down.filter(|_| !legs.is_empty()).map_or(0.0, |d| soft((d - 0.98) * long) * soft(arm * 1.6 - leg + 12.0));
            let shoe = shoes.iter().map(|(a, v, shank)| soft((p.0 - a.0) * v.0 + (p.1 - a.1) * v.1 + 2.0) * soft(shank * 0.7 - far(p, *a)) * other(p, *a, *shank)).fold(0.0, f32::max);
            // what is far from the neck and no arm: fingers, spread, or a wrist
            let is_neck = if long > 0.0 { soft(long * 0.5 - collar) } else { 1.0 };
            let stray = s * (1.0 - hand) * (1.0 - is_leg) * (1.0 - is_arm.max(is_neck));
            let fingers = hands.iter().map(|(h, r)| soft(r * 2.0 - far(p, *h))).fold(0.0, f32::max);
            let hand = (hand + if s > 0.0 { stray / s * fingers } else { 0.0 }).min(1.0);
            let rest = s * (1.0 - hand);
            let v = [rest * (1.0 - is_leg) * (1.0 - is_arm) * is_neck, rest * (1.0 - is_leg) * is_arm, s * hand, rest * is_leg, c * (1.0 - low) * (1.0 - shoe), c * low * (1.0 - shoe), c_or_worn * shoe];
            for ((_, o), v) in out.iter_mut().zip(v) {
                o.data[i] = v;
            }
        }
        out
    }
}
