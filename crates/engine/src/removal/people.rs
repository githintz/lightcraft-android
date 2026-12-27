//! Who in a photo could be removed: a model outside the engine outlines people and things in the
//! whole photo and in parts of it ([`View`]), and this makes one list of people of it, each with
//! what goes along (a bicycle, a bag, the shadow), and says who had better stay.

use lightcraft_pipeline::geometry::Frame;

use super::found::{Area, Fill, Picture};
use super::median;

/// What a model outlined, in a part of the photo: `rect` of it (0 to 1), as `width` × `height`
/// values from 0 to 255.
#[derive(Clone, Debug)]
pub struct Outline {
    /// Which kind of thing, as COCO counts them (0: a person).
    pub label: u32,
    pub score: f32,
    pub rect: [f64; 4],
    pub width: usize,
    pub height: usize,
    pub data: Vec<u8>,
}

/// A part of the photo (0 to 1) the model looked at, and what it saw there.
#[derive(Clone, Debug)]
pub struct View {
    pub rect: [f64; 4],
    pub outlines: Vec<Outline>,
}

/// Why something found isn't chosen from the start.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stays {
    /// The largest person, or one about as large: whom the photo is of.
    Subject,
    /// Somebody in a car: it would drive by itself.
    Vehicle,
    /// A line in front of something other than the sky: what is behind it has to be made up.
    Covering,
}

/// Something found.
#[derive(Clone, Debug, PartialEq)]
pub struct Found {
    pub area: Area,
    pub stays: Option<Stays>,
    pub fill: Fill,
}

const PERSON: u32 = 0;
/// Bicycle, motorcycle.
const RIDDEN: [u32; 2] = [1, 3];
/// Dog, backpack, umbrella, handbag, tie, suitcase, frisbee, skis, snowboard, ball, kite, bats and
/// gloves, skateboard, surfboard, racket, phone.
const CARRIED: [u32; 17] = [16, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 67];
/// Car, aeroplane, bus, train, truck, boat.
const VEHICLE: [u32; 6] = [2, 4, 5, 6, 7, 8];
/// Below this the model is guessing.
const SURE: f32 = 0.4;
const SURE_THING: f32 = 0.3;
/// More people than this aren't listed one by one.
const MOST: usize = 40;

struct Seen {
    rank: f32,
    area: Area,
    size: usize,
}

/// Everything outlined, once: the same thing seen in the whole photo and in a part of it is one.
fn once(p: &Picture, views: &[View], wanted: &dyn Fn(u32) -> bool, sure: f32) -> Vec<Seen> {
    let (w, h) = (p.width as f64, p.height as f64);
    let mut all = Vec::new();
    for v in views {
        let whole = v.rect[2] - v.rect[0] > 0.99 && v.rect[3] - v.rect[1] > 0.99;
        for o in v.outlines.iter().filter(|o| wanted(o.label) && o.score >= sure && o.width > 0 && o.data.len() == o.width * o.height) {
            // cut off where the part ends, but not where the photo does
            let edge = 0.012;
            let cut = (0..2).any(|i| (v.rect[i] > 0.001 && o.rect[i] - v.rect[i] < edge) || (v.rect[i + 2] < 0.999 && v.rect[i + 2] - o.rect[i + 2] < edge));
            let r = [o.rect[0] * w, o.rect[1] * h, o.rect[2] * w, o.rect[3] * h];
            let (kx, ky) = (o.width as f64 / (r[2] - r[0]).max(1e-6), o.height as f64 / (r[3] - r[1]).max(1e-6));
            let b = [r[0].max(0.0) as usize, r[1].max(0.0) as usize, r[2].ceil().max(0.0) as usize, r[3].ceil().max(0.0) as usize];
            let Some(area) = Area::of((p.width, p.height), b, |x, y| {
                let (u, v) = ((x as f64 + 0.5 - r[0]) * kx, (y as f64 + 0.5 - r[1]) * ky);
                u >= 0.0 && v >= 0.0 && u < o.width as f64 && v < o.height as f64 && o.data[v as usize * o.width + u as usize] >= 110
            }) else {
                continue;
            };
            // (seen closer, its outline is finer)
            let rank = o.score + if whole { 0.0 } else { 0.06 } - if cut { 1.0 } else { 0.0 };
            all.push(Seen { rank, size: area.count(), area });
        }
    }
    all.sort_by(|a, b| b.rank.total_cmp(&a.rank));
    let mut out: Vec<Seen> = Vec::new();
    for s in all {
        let same = |k: &Seen| s.area.shared(&k.area) * 2 > s.size.min(k.size);
        if s.size > 12 && !out.iter().any(same) {
            out.push(s);
        }
    }
    out
}

/// The people in photo `p`, and what of it goes with each.
pub fn people(p: &Picture, views: &[View]) -> Vec<Found> {
    let mut who = once(p, views, &|l| l == PERSON, SURE);
    who.truncate(MOST);
    if who.is_empty() {
        return Vec::new();
    }
    let ridden = once(p, views, &|l| RIDDEN.contains(&l), SURE_THING);
    let carried = once(p, views, &|l| CARRIED.contains(&l), SURE_THING);
    let vehicles = once(p, views, &|l| VEHICLE.contains(&l), SURE_THING);

    // whom the photo is of: the largest, and those about as large, unless even they are small in it
    let tall = |s: &Seen| s.area.width.max(s.area.height) as f64 / p.width.min(p.height) as f64;
    let largest = who.iter().max_by_key(|s| s.size).map_or((0, false), |s| (s.size, tall(s) > 0.36));
    let stays = |s: &Seen| {
        if vehicles.iter().any(|v| inside(&s.area, &v.area)) {
            Some(Stays::Vehicle)
        } else if largest.1 && s.size * 2 >= largest.0 {
            Some(Stays::Subject)
        } else {
            None
        }
    };
    let stay: Vec<Option<Stays>> = who.iter().map(stays).collect();

    // each thing goes with the one person it belongs to
    let mut with: Vec<Area> = who.iter().map(|s| s.area.clone()).collect();
    for (t, rides) in ridden.iter().map(|t| (t, true)).chain(carried.iter().map(|t| (t, false))) {
        let near = t.area.grown((p.width.max(p.height) as f32 * 0.003).max(2.0));
        let owner = (0..who.len())
            .filter(|i| {
                let (a, b) = (&who[*i].area, &t.area);
                let over = (a.x + a.width).min(b.x + b.width).saturating_sub(a.x.max(b.x));
                // (somebody on a bicycle is above its wheels; a bag isn't larger than who carries it)
                if rides { over * 2 > a.width.min(b.width) && a.y < b.y + b.height / 3 && t.size < who[*i].size * 8 } else { t.size < who[*i].size * 3 / 2 }
            })
            .map(|i| (i, near.shared(&who[i].area)))
            .filter(|(_, n)| *n > 0)
            .max_by_key(|(_, n)| *n);
        if let Some((i, _)) = owner {
            with[i] = with[i].with(&t.area);
        }
    }

    let grey = p.grey();
    // (nobody's shadow: other people, and things that stand there anyway)
    let things: Vec<Area> = with.iter().cloned().chain(vehicles.iter().map(|v| v.area.clone())).collect();
    let mut out = Vec::new();
    for (i, (a, stays)) in with.iter().zip(stay).enumerate() {
        let shadow = if stays == Some(Stays::Vehicle) { None } else { shadow(p, &grey, a, &things, i) };
        out.push(Found { area: shadow.map_or_else(|| a.clone(), |s| a.with(&s)), stays, fill: Fill::Model });
    }
    out
}

/// Whether `a` sits in vehicle `v`: over it, and not on the ground beside or in front of it.
fn inside(a: &Area, v: &Area) -> bool {
    let over = |a0: usize, a1: usize, b0: usize, b1: usize| a1.min(b1).saturating_sub(a0.max(b0)) as f64 / (a1 - a0) as f64;
    let (wide, high) = (over(a.x, a.x + a.width, v.x, v.x + v.width), over(a.y, a.y + a.height, v.y, v.y + v.height));
    let (feet, wheels) = ((a.y + a.height) as f64, (v.y + v.height) as f64);
    wide > 0.8 && high > 0.55 && feet < wheels - v.height as f64 * 0.12 && a.count() * 2 < v.count()
}

/// The shadow `things[me]` throws: dark ground beside its feet, all in one piece with them.
fn shadow(p: &Picture, grey: &[f32], a: &Area, things: &[Area], me: usize) -> Option<Area> {
    let (w, h) = (a.width as f64, a.height as f64);
    let side = (w.max(h) * 0.9) as usize;
    let (x0, x1) = (a.x.saturating_sub(side), (a.x + a.width + side).min(p.width));
    let (y0, y1) = (a.y + (h * 0.55) as usize, (a.y + a.height + (h * 0.3) as usize + 2).min(p.height));
    if a.count() < 60 || y1 <= y0 + 2 {
        return None;
    }
    let (rw, rh) = (x1 - x0, y1 - y0);
    let at = |i: usize| (x0 + i % rw, y0 + i / rw);
    // (outlines are a little too narrow: what is just outside them is still the person)
    let near = (p.width.max(p.height) as f32 * 0.002).max(1.5);
    let body = a.grown(near);
    let taken = |x: usize, y: usize| things.iter().enumerate().any(|(i, t)| i != me && t.has(x, y));
    let mut ground: Vec<f32> = (0..rw * rh).step_by((rw * rh / 6000).max(1)).map(at).filter(|&(x, y)| !body.has(x, y) && !taken(x, y)).map(|(x, y)| grey[y * p.width + x]).collect();
    let light = median(&mut ground)?;
    // in the dark, or on ground that is patchy anyway, nothing can be told apart
    let dark = light * 0.8 - 4.0;
    let patchy = ground.iter().filter(|v| **v < dark).count() as f64 / ground.len() as f64;
    if light < 45.0 || patchy > 0.3 {
        return None;
    }
    let is_dark: Vec<bool> = (0..rw * rh).map(at).map(|(x, y)| grey[y * p.width + x] < dark && !body.has(x, y) && !taken(x, y)).collect();
    // from the feet on, over gaps of a pixel or two
    let feet = a.y + a.height - (h * 0.14).max(2.0) as usize;
    let mut on = vec![false; rw * rh];
    let mut todo: Vec<usize> = (0..rw * rh)
        .filter(|&i| {
            let (x, y) = at(i);
            y >= feet && body.has(x, y)
        })
        .collect();
    let gap = 2 + near as usize;
    while let Some(i) = todo.pop() {
        let (x, y) = (i % rw, i / rw);
        for ny in y.saturating_sub(gap)..(y + gap + 1).min(rh) {
            for nx in x.saturating_sub(gap)..(x + gap + 1).min(rw) {
                let j = ny * rw + nx;
                if is_dark[j] && !on[j] {
                    on[j] = true;
                    todo.push(j);
                }
            }
        }
    }
    let area = Area::of((p.width, p.height), [x0, y0, x1, y1], |x, y| on[(y - y0) * rw + x - x0])?;
    // reaching the end of what was looked at, or far larger than who throws it: something else that is dark
    let n = area.count();
    let ends = area.y == y0 || (area.x == x0 && x0 > 0) || (area.x + area.width == x1 && x1 < p.width) || (area.y + area.height == y1 && y1 < p.height);
    let thrown = n * 20 > a.count() && n < a.count() * 3 / 2 && !ends;
    thrown.then(|| area.grown(near))
}

/// `found` (on a photo without its lens corrections) as the editor shows the photo, on `width` ×
/// `height` places, a little wider than the model's outlines.
pub fn shown(found: Vec<Found>, frame: &Frame, width: usize, height: usize) -> Vec<Found> {
    let long = width.max(height) as f32;
    found
        .into_iter()
        .filter_map(|f| {
            let area = f.area.shown(frame, width, height)?;
            let by = (long * 0.003 + area.width.max(area.height) as f32 * 0.02).min(long * 0.01).max(2.0);
            Some(Found { area: area.grown(by), ..f })
        })
        .collect()
}
