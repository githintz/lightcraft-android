//! What hangs on wires in the sky: hangers, clamps, crossings, the thin wires between them. Everything
//! there that isn't sky and touches a wire that was found goes with it, as long as it is small and made of
//! something thin, and isn't a piece of what stands there: a mast, an aerial, a branch, a roof.

use rayon::prelude::*;

use super::{depth, median, wider};

type Place = (f32, f32);

/// The largest of `v` within `r` places in a row and a column.
fn most(v: &[f32], w: usize, h: usize, r: usize) -> Vec<f32> {
    let each = |f: &(dyn Fn(usize, usize) -> f32 + Sync)| -> Vec<f32> { (0..w * h).into_par_iter().with_min_len(w).map(|i| f(i % w, i / w)).collect() };
    let rows = each(&|x, y| v[y * w + x.saturating_sub(r)..y * w + (x + r + 1).min(w)].iter().copied().fold(f32::MIN, f32::max));
    each(&|x, y| (y.saturating_sub(r)..(y + r + 1).min(h)).map(|y| rows[y * w + x]).fold(f32::MIN, f32::max))
}

/// How much darker each place of the `sky` is than what is on both sides of it, where that is less than
/// `2 * r` away: clouds don't count, however dark. Brighter for `sign` -1.
fn thinner(grey: &[f32], sky: &[bool], w: usize, h: usize, r: usize, sign: f32) -> Vec<f32> {
    let own: Vec<f32> = grey.iter().zip(sky).map(|(g, s)| if *s { g * sign } else { f32::MIN }).collect();
    let up: Vec<f32> = most(&own, w, h, r).into_iter().map(|v| if v == f32::MIN { f32::MIN } else { -v }).collect();
    let filled = most(&up, w, h, r);
    (0..w * h).map(|i| if sky[i] { -filled[i] - own[i] } else { 0.0 }).collect()
}

/// For each of the wires (`ways`, each with its thickness), the places of the picture that go with it.
/// `sky`: the sky, with the gaps that wires leave in it closed; `u`: pixels for each of a picture 1200 long.
pub(super) fn hanging(grey: &[f32], sky: &[bool], w: usize, h: usize, u: f32, ways: &[(Vec<Place>, f32)]) -> Vec<Vec<usize>> {
    let mut out = vec![Vec::new(); ways.len()];
    if ways.is_empty() {
        return out;
    }
    let r = (8.0 * u).round() as usize;
    let dark = thinner(grey, sky, w, h, r, 1.0);
    // (the sky between two dark wires isn't something bright)
    let filled: Vec<f32> = grey.iter().zip(&dark).map(|(g, d)| g + d).collect();
    let light = thinner(&filled, sky, w, h, r, -1.0);
    let off: Vec<f32> = dark.iter().zip(&light).map(|(d, l)| if d > l { -d } else { *l }).collect();
    let noise = {
        let mut v: Vec<f32> = off.iter().zip(sky).step_by(7).filter(|(_, p)| **p).map(|(o, _)| o.abs()).collect();
        median(&mut v).unwrap_or(1.0)
    };
    // clearly not sky, and what goes on from there faintly
    let (faint, clear) = ((3.0 * noise).clamp(7.0, 14.0), (5.0 * noise).clamp(12.0, 24.0));
    // (the edge of a cloud is soft: a thing has places that stand out from what is right beside them)
    let fine = (3.0 * u).round().max(1.0) as usize;
    let (dark, light) = (thinner(grey, sky, w, h, fine, 1.0), thinner(&filled, sky, w, h, fine, -1.0));
    let sharp: Vec<bool> = dark.iter().zip(&light).map(|(d, l)| d.max(*l) >= 0.6 * clear).collect();
    // which wire is nearest, a little beside it
    let mut whose = vec![0u16; w * h];
    for (n, (way, thick)) in ways.iter().enumerate() {
        let r = (thick / 2.0 + 2.5 * u).ceil() as i32;
        for s in way.windows(2) {
            let steps = (s[1].0 - s[0].0).hypot(s[1].1 - s[0].1).ceil().max(1.0) as usize;
            for k in 0..steps {
                let t = k as f32 / steps as f32;
                let (x, y) = ((s[0].0 + (s[1].0 - s[0].0) * t) as i32, (s[0].1 + (s[1].1 - s[0].1) * t) as i32);
                for (dx, dy) in (-r..=r).flat_map(|dy| (-r..=r).map(move |dx| (dx, dy))).filter(|(dx, dy)| dx * dx + dy * dy <= r * r) {
                    let (x, y) = (x + dx, y + dy);
                    if x >= 0 && y >= 0 && (x as usize) < w && (y as usize) < h && whose[y as usize * w + x as usize] == 0 {
                        whose[y as usize * w + x as usize] = n as u16 + 1;
                    }
                }
            }
        }
    }
    let odd: Vec<bool> = off.iter().zip(&whose).map(|(o, n)| *n == 0 && o.abs() >= faint).collect();
    // near ones count as one thing
    let near = wider(&odd, w, h, 1.5 * u);
    let edge = wider(&sky.iter().map(|s| !s).collect::<Vec<_>>(), w, h, 2.0 * u);
    let long = w.max(h) as f32;
    let mut label = vec![false; w * h];
    let mut things: Vec<(Vec<usize>, u16)> = Vec::new();
    let mut stands = vec![false; w * h];
    for start in 0..w * h {
        if !near[start] || label[start] || whose[start] > 0 {
            continue;
        }
        label[start] = true;
        let (mut todo, mut all) = (vec![start], Vec::new());
        let mut touches = std::collections::HashMap::new();
        let mut at_edge = 0usize;
        while let Some(i) = todo.pop() {
            all.push(i);
            at_edge += usize::from(edge[i]);
            let (x, y) = (i % w, i / w);
            for (nx, ny) in [(x.wrapping_sub(1), y), (x + 1, y), (x, y.wrapping_sub(1)), (x, y + 1)] {
                if nx < w && ny < h {
                    let j = ny * w + nx;
                    if whose[j] > 0 {
                        *touches.entry(whose[j]).or_insert(0usize) += 1;
                    } else if near[j] && !label[j] {
                        label[j] = true;
                        todo.push(j);
                    }
                }
            }
        }
        let own: Vec<usize> = all.iter().copied().filter(|i| odd[*i]).collect();
        if own.iter().filter(|i| off[**i].abs() >= clear).count() < 3 || own.iter().filter(|i| sharp[**i]).count() < 3 {
            continue;
        }
        let mut b = [usize::MAX, usize::MAX, 0, 0];
        for i in &all {
            let (x, y) = (i % w, i / w);
            b = [b[0].min(x), b[1].min(y), b[2].max(x + 1), b[3].max(y + 1)];
        }
        let size = (b[2] - b[0]).max(b[3] - b[1]) as f32;
        // how thick it is: a hanger is made of rods
        let (bw, bh) = (b[2] - b[0] + 2, b[3] - b[1] + 2);
        let mut part = vec![false; bw * bh];
        all.iter().for_each(|i| part[(i / w - b[1] + 1) * bw + i % w - b[0] + 1] = true);
        let deep = depth(&part, bw, bh, true).into_iter().fold(0.0f32, f32::max) - 1.5 * u;
        let who = touches.iter().max_by_key(|(_, n)| **n).map(|(k, _)| *k);
        let Some(who) = who else { continue };
        if size > 0.16 * long || deep > 6.0 * u || at_edge * 16 > all.len() {
            // (a mast, a branch, a roof)
            own.iter().filter(|i| off[**i].abs() >= clear).for_each(|i| stands[*i] = true);
            continue;
        }
        things.push((all, who));
    }
    // what goes on beyond the wire as something that stands there belongs to that
    let band = ways.iter().map(|(_, t)| t + 8.0 * u).fold(0.0, f32::max) + 2.0 * u;
    loop {
        let beyond = wider(&stands, w, h, band);
        let (gone, left): (Vec<_>, Vec<_>) = things.into_iter().partition(|(all, _)| all.iter().any(|i| beyond[*i] && off[*i].abs() >= clear));
        things = left;
        if gone.is_empty() {
            break;
        }
        gone.iter().flat_map(|(all, _)| all).filter(|i| off[**i].abs() >= clear).for_each(|i| stands[*i] = true);
    }
    for (all, who) in things {
        out[who as usize - 1].extend(all);
    }
    // and what is thicker than the wire just beside it
    let beyond = wider(&stands, w, h, band);
    let crisp = wider(&sharp, w, h, 5.0 * u);
    let beside: Vec<bool> = (0..w * h).map(|i| whose[i] > 0 && off[i].abs() >= faint && crisp[i] && !beyond[i]).collect();
    for (i, on) in wider(&beside, w, h, 1.2 * u).into_iter().enumerate() {
        if on && whose[i] > 0 {
            out[whose[i] as usize - 1].push(i);
        }
    }
    out
}
