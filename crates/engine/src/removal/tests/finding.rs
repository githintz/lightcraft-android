//! Finding people and power lines, and taking them out one by one.

use super::super::found::{Area, Picture, apart};
use super::super::lines::Ground;
use super::super::people::{Found, Outline, Stays, View, people};
use super::super::sky::BLENDED;
use super::super::{lines, people as who};
use super::*;

const W: usize = 800;
const H: usize = 600;

/// A picture as the models get it, `at` giving each pixel's grey.
fn picture(w: usize, h: usize, at: impl Fn(f32, f32) -> f32) -> Vec<u8> {
    (0..w * h).flat_map(|i| [at((i % w) as f32 + 0.5, (i / w) as f32 + 0.5).clamp(0.0, 255.0) as u8; 4]).collect()
}

/// The model's outline of a filled box (in pixels of the photo) seen in the part `view` of it.
fn outline(label: u32, score: f32, b: [f64; 4], view: [f64; 4]) -> Outline {
    let r = [b[0].max(view[0]), b[1].max(view[1]), b[2].min(view[2]), b[3].min(view[3])];
    let rect = [r[0] / W as f64, r[1] / H as f64, r[2] / W as f64, r[3] / H as f64];
    Outline { label, score, rect, width: 20, height: 20, data: vec![255; 400] }
}

const ALL: [f64; 4] = [0.0, 0.0, W as f64, H as f64];

fn view(v: [f64; 4], things: &[(u32, f32, [f64; 4])]) -> View {
    let rect = [v[0] / W as f64, v[1] / H as f64, v[2] / W as f64, v[3] / H as f64];
    let seen = things.iter().filter(|(_, _, b)| b[0] < v[2] - 2.0 && b[2] > v[0] + 2.0 && b[1] < v[3] - 2.0 && b[3] > v[1] + 2.0);
    View { rect, outlines: seen.map(|(l, s, b)| outline(*l, *s, *b, v)).collect() }
}

fn stays(f: &[Found]) -> Vec<Option<Stays>> {
    f.iter().map(|f| f.stays).collect()
}

#[test]
fn everybody_is_listed_once_also_when_seen_in_parts() {
    let rgba = picture(W, H, |_, _| 180.0);
    let p = Picture::new(W, H, &rgba).unwrap();
    // two small people; one is cut by the edge of the parts
    let things = [(0, 0.8, [100.0, 300.0, 120.0, 360.0]), (0, 0.7, [440.0, 300.0, 465.0, 370.0])];
    let views = [view(ALL, &things), view([0.0, 0.0, 450.0, 600.0], &things), view([350.0, 0.0, 800.0, 600.0], &things)];
    let f = people(&p, &views);
    assert_eq!(stays(&f), [None, None]);
    assert!(f.iter().any(|f| f.area.has(110, 330)) && f.iter().any(|f| f.area.has(445, 330) && f.area.has(460, 330)), "whole, not the part that was cut");
    // somebody the model only guesses at isn't anybody
    assert!(people(&p, &[view(ALL, &[(0, 0.3, [100.0, 300.0, 120.0, 360.0])])]).is_empty());
}

#[test]
fn the_subject_and_who_sits_in_a_car_stay() {
    let rgba = picture(W, H, |_, _| 180.0);
    let p = Picture::new(W, H, &rgba).unwrap();
    let f = people(&p, &[view(ALL, &[
        (0, 0.9, [300.0, 150.0, 420.0, 550.0]),
        (0, 0.9, [440.0, 180.0, 540.0, 540.0]),
        (0, 0.8, [60.0, 300.0, 85.0, 370.0]),
        (2, 0.8, [600.0, 300.0, 790.0, 420.0]),
        (0, 0.8, [660.0, 310.0, 690.0, 350.0]),
    ])]);
    let at = |x, y| f.iter().find(|f| f.area.has(x, y)).unwrap().stays;
    assert_eq!((at(350, 300), at(500, 300), at(70, 330), at(670, 330)), (Some(Stays::Subject), Some(Stays::Subject), None, Some(Stays::Vehicle)));
    // somebody in front of the car isn't in it; and a small largest one is no subject
    let f = people(&p, &[view(ALL, &[(2, 0.8, [500.0, 300.0, 790.0, 420.0]), (0, 0.8, [600.0, 330.0, 630.0, 430.0])])]);
    assert_eq!(stays(&f), [None]);
}

#[test]
fn a_bicycle_a_bag_and_the_shadow_go_along() {
    // a dark streak on the ground from the feet to the right
    let rgba = picture(W, H, |x, y| if (425.0..520.0).contains(&x) && (385.0..396.0).contains(&y) { 90.0 } else { 190.0 });
    let p = Picture::new(W, H, &rgba).unwrap();
    let f = people(&p, &[view(ALL, &[
        (0, 0.9, [400.0, 280.0, 430.0, 380.0]),
        (1, 0.8, [370.0, 330.0, 460.0, 395.0]),
        (26, 0.6, [428.0, 310.0, 440.0, 330.0]),
        (0, 0.9, [100.0, 280.0, 130.0, 395.0]),
        // a bicycle nobody rides
        (1, 0.8, [600.0, 330.0, 690.0, 395.0]),
    ])]);
    assert_eq!(f.len(), 2);
    let rider = f.iter().find(|f| f.area.has(410, 300)).unwrap();
    assert!(rider.area.has(380, 380) && rider.area.has(435, 320) && rider.area.has(505, 390), "wheels, bag, shadow");
    let walker = f.iter().find(|f| f.area.has(110, 300)).unwrap();
    assert!(!walker.area.has(380, 380) && walker.area.width < 45, "no shadow, no bicycle of another's");
    assert!(!f.iter().any(|f| f.area.has(640, 380)));
}

#[test]
fn what_is_found_comes_where_the_editor_shows_it() {
    for o in [Orientation::Normal, Orientation::Rotate90] {
        let mut s = DevelopSettings { orientation: o, ..DevelopSettings::default() };
        s.optics.distortion = 30.0;
        let fr = Frame::new(1200, 800, &s, false).for_mask(true).into_owned();
        let (w, h) = (fr.ow as usize / 2, fr.oh as usize / 2);
        let area = Area::of((w, h), [w / 10, h / 4, w / 5, h / 2], |_, _| true).unwrap();
        let out = who::shown(vec![Found { area, stays: None, fill: Fill::Model }], &fr, w, h);
        let c = fr.mask_to_norm(Point::new(0.15, 0.375));
        assert!(out[0].area.has((c.x * w as f64) as usize, (c.y * h as f64) as usize), "{o:?}");
        let corner = fr.mask_to_norm(Point::new(0.1, 0.25));
        let r = out[0].area.rect();
        assert!((r[0] as f64 - corner.x * w as f64).abs() < 14.0 && (r[1] as f64 - corner.y * h as f64).abs() < 14.0, "{o:?} {r:?}");
    }
}

// ---- power lines

const SIDE: usize = 128;

/// Sky down to `ground` (0 to 1), as the model answers.
fn sky(ground: f64) -> Vec<f32> {
    (0..SIDE * SIDE).map(|i| if ((i / SIDE) as f64 + 0.5) / (SIDE as f64) < ground { 5.0 } else { -5.0 }).collect()
}

/// How much of a pixel a line `thick` pixels thick covers `far` from its middle.
fn cover(far: f32, thick: f32) -> f32 {
    ((thick / 2.0 + 0.5 - far.abs()).clamp(0.0, 1.0)).min(thick)
}

fn noise(x: f32, y: f32) -> f32 {
    ((((x as u32 * 7919 + y as u32 * 104_729) ^ (x as u32 * y as u32)) % 97) as f32 / 97.0 - 0.5) * 6.0
}

/// Sky over a dark roof (from `roof` down), with sagging wires `ys` (where each starts at the left, 0 to 1), running on over the roof.
fn wires(w: usize, h: usize, ys: &[f32], thick: f32, roof: f32) -> Vec<u8> {
    picture(w, h, |x, y| {
        let (u, base) = (x / w as f32, 150.0 + 60.0 * y / h as f32 + noise(x, y));
        let base = if y > roof * h as f32 { 80.0 + noise(x, y) } else { base };
        ys.iter().fold(base, |v, s| {
            let at = (s + 0.12 * u + 0.1 * u * (1.0 - u)) * h as f32;
            let c = cover((y - at) * 0.99, thick);
            v * (1.0 - c) + 35.0 * c
        })
    })
}

#[test]
fn wires_in_the_sky_are_found_each_by_itself() {
    for (thick, gap) in [(0.8, 0.12), (2.0, 0.018), (5.0, 0.12)] {
        let ys: Vec<f32> = (0..4).map(|i| 0.1 + gap * i as f32).collect();
        let rgba = wires(1200, 800, &ys, thick, 0.8);
        let found = lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &sky(0.8), &[], SIDE);
        assert_eq!(found.len(), 4, "{thick} pixels thick: {:?}", found.iter().map(|l| (l.points[0], l.thick)).collect::<Vec<_>>());
        for l in &found {
            let (a, b) = (l.points[0], l.points[l.points.len() - 1]);
            assert!(a.x.min(b.x) < 0.01 && a.x.max(b.x) > 0.99, "from edge to edge");
            assert!(!l.covering && l.thick * 1200.0 < f64::from(thick) + 2.0);
        }
    }
}

#[test]
fn clouds_masts_branches_and_roof_edges_are_no_wires() {
    let none = |at: &dyn Fn(f32, f32) -> f32, what: &str| {
        let rgba = picture(1200, 800, at);
        let found = lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &sky(0.8), &[], SIDE);
        assert!(found.is_empty(), "{what}: {found:?}");
    };
    let base = |x: f32, y: f32| 150.0 + 60.0 * y / 800.0 + noise(x, y);
    none(&|x, y| base(x, y) + 9.0 * (-((y - 300.0 - x * 0.05) / 9.0).powi(2)).exp(), "a streak of cloud");
    none(&|x, y| if (x - 600.0).abs() < 2.0 && y > 100.0 { 40.0 } else { base(x, y) }, "a mast");
    none(&|x, y| if (x > 400.0 && x < 640.0) && (y - 300.0 - (x - 400.0) * 0.3).abs() < 1.5 { 40.0 } else { base(x, y) }, "a stick that ends in the sky");
    none(&|x, y| if y > 640.0 { 60.0 } else { base(x, y) }, "a roof");
    // and without sky nothing is looked for
    let rgba = wires(1200, 800, &[0.2], 2.0, 0.8);
    assert!(lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &[-3.0; SIDE * SIDE], &[], SIDE).is_empty());
}

/// How far (`x`, `y`) is from the line between two places.
fn to_line(x: f32, y: f32, (ax, ay): (f32, f32), (bx, by): (f32, f32)) -> f32 {
    let (dx, dy) = (bx - ax, by - ay);
    let t = (((x - ax) * dx + (y - ay) * dy) / (dx * dx + dy * dy)).clamp(0.0, 1.0);
    (x - ax - dx * t).hypot(y - ay - dy * t)
}

#[test]
fn what_hangs_on_a_wire_goes_with_it_and_a_mast_stays() {
    // two wires, a rod between them with a clamp, a mast from the ground through the lower one, a dark cloud
    let rgba = picture(1200, 800, |x, y| {
        let mut v = 170.0 + noise(x, y) - 14.0 * (-((x - 900.0) / 70.0).powi(2) - ((y - 330.0) / 40.0).powi(2)).exp();
        for (a, b, thick) in [
            ((0.0, 200.0), (1200.0, 240.0), 2.0),
            ((0.0, 300.0), (1200.0, 380.0), 2.0),
            ((400.0, 215.0), (460.0, 330.0), 4.0),
            ((430.0, 262.0), (446.0, 262.0), 9.0),
            ((700.0, 320.0), (700.0, 800.0), 5.0),
        ] {
            let c = cover(to_line(x, y, a, b), thick);
            v = v * (1.0 - c) + 30.0 * c;
        }
        if y > 640.0 { 60.0 } else { v }
    });
    let found = lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &sky(0.8), &[], SIDE);
    assert_eq!(found.len(), 2, "{:?}", found.iter().map(|l| (l.points[0], l.beside.len())).collect::<Vec<_>>());
    let out = lines::shown(found, &Frame::new(1200, 800, &DevelopSettings::default(), false), 1200, 800);
    let has = |x: usize, y: usize| out.iter().any(|f| f.area.has(x, y));
    assert!(out.iter().all(|f| f.fill == Fill::Sky && f.stays.is_none()));
    for (x, y) in [(415, 244), (430, 262), (446, 265), (440, 292), (300, 210), (300, 320)] {
        assert!(has(x, y), "({x}, {y}) goes too");
    }
    for (x, y) in [(700, 326), (700, 365), (700, 500), (900, 330), (380, 262), (500, 262)] {
        assert!(!has(x, y), "({x}, {y}) stays");
    }
}

#[test]
fn the_arm_of_a_lamp_is_only_offered() {
    let mut answer = sky(0.8);
    // (a wall on the left; the lamp isn't sky either)
    for (i, v) in answer.iter_mut().enumerate() {
        let (x, y) = ((i % SIDE) as f32 / SIDE as f32 * 1200.0, (i / SIDE) as f32 / SIDE as f32 * 800.0);
        if x < 200.0 || ((x - 420.0) / 36.0).powi(2) + ((y - 262.0) / 20.0).powi(2) < 1.0 {
            *v = -5.0;
        }
    }
    let rgba = picture(1200, 800, |x, y| {
        let c = cover(to_line(x, y, (200.0, 310.0), (400.0, 265.0)), 4.0);
        let v = (170.0 + noise(x, y)) * (1.0 - c) + 30.0 * c;
        if x < 200.0 || y > 640.0 || ((x - 420.0) / 36.0).powi(2) + ((y - 262.0) / 20.0).powi(2) < 1.0 { 60.0 } else { v }
    });
    let found = lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &answer, &[], SIDE);
    assert!(found.len() == 1 && found[0].doubtful && found[0].beside.is_empty(), "{found:?}");
}

#[test]
fn a_thin_wire_is_found_again_behind_a_spire() {
    let spire = |x: f32| (500.0..560.0).contains(&x);
    let mut answer = sky(0.8);
    answer.iter_mut().enumerate().filter(|(i, _)| spire((i % SIDE) as f32 / SIDE as f32 * 1200.0)).for_each(|(_, v)| *v = -5.0);
    // left of the spire there is only a small piece of sky, up to a tower
    answer.iter_mut().enumerate().filter(|(i, _)| ((i % SIDE) as f32) < SIDE as f32 * 0.36).for_each(|(_, v)| *v = -5.0);
    let rgba = picture(1200, 800, |x, y| {
        if spire(x) || x < 432.0 || y > 640.0 {
            return 70.0 + noise(x, y) * 4.0;
        }
        let c = cover((y - 200.0 - x * 0.1) * 0.995, 1.2) * 0.6;
        (170.0 + noise(x, y)) * (1.0 - c) + 30.0 * c
    });
    let found = lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &answer, &[], SIDE);
    let at = |x: f64| found.iter().filter(|l| l.points.iter().map(|p| p.x).fold(1.0, f64::min) < x && l.points.iter().map(|p| p.x).fold(0.0, f64::max) > x).map(|l| (l.covering, l.doubtful)).collect::<Vec<_>>();
    assert_eq!((at(0.7), at(0.44), at(0.39)), (vec![(false, false)], vec![(true, false)], vec![(false, false)]), "{found:?}");
}

#[test]
fn where_a_wire_runs_on_over_a_roof_is_a_piece_of_its_own() {
    let rgba = picture(1200, 800, |x, y| {
        let base = if y > 480.0 { 95.0 } else { 190.0 } + noise(x, y) * 0.5;
        let c = cover((y - 200.0 - x * 0.35) * 0.944, 3.0);
        base * (1.0 - c) + 25.0 * c
    });
    let p = Picture::new(1200, 800, &rgba).unwrap();
    let found = lines::lines(&p, &sky(0.6), &[], SIDE);
    assert_eq!(found.iter().map(|l| l.covering).collect::<Vec<_>>().len(), 2, "{found:?}");
    let out = lines::shown(found, &Frame::new(1200, 800, &DevelopSettings::default(), false), 1200, 800);
    let (on_sky, on_roof) = (out.iter().find(|f| f.fill == Fill::Sky).unwrap(), out.iter().find(|f| f.fill == Fill::Model).unwrap());
    // (it goes on so clearly there that it is the same wire)
    assert_eq!((on_sky.stays, on_roof.stays), (None, None));
    assert!(on_sky.area.has(400, 340) && on_roof.area.has(900, 515) && !on_sky.area.has(900, 515));
}

/// What is where: `far` down to `land`, `under` below.
fn ground(land: f32, far: Ground, under: Ground) -> Vec<Ground> {
    (0..SIDE * SIDE).map(|i| if ((i / SIDE) as f32) < land * SIDE as f32 { far } else { under }).collect()
}

/// A wooded slope: rough, light and dark.
fn woods(x: f32, y: f32) -> f32 {
    let n = |k: f32| noise((x / k).floor() + 50.0, (y / k).floor() + 90.0) / 6.0;
    130.0 + 45.0 * n(9.0) + 30.0 * n(4.0) + 20.0 * n(2.0)
}

#[test]
fn wires_in_front_of_a_mountain_are_found_and_followed_across_houses() {
    let wire = |x: f32, s: f32| s + 0.1 * x + 60.0 * (x / 1200.0) * (1.0 - x / 1200.0);
    let rgba = picture(1200, 800, |x, y| {
        // no sky at all; houses to the left, with a gutter that lies as wires do
        let house = x < 350.0;
        let base = if house { if (y - 500.0).abs() < 2.0 { 60.0 } else { 190.0 + noise(x, y) } } else { woods(x, y) };
        [150.0f32, 260.0].iter().fold(base, |v, s| {
            let c = cover((y - wire(x, *s)) * 0.99, 2.0);
            v * (1.0 - c) + 15.0 * c
        })
    });
    let p = Picture::new(1200, 800, &rgba).unwrap();
    let nowhere = [-3.0; SIDE * SIDE];
    let around: Vec<Ground> = (0..SIDE * SIDE).map(|i| if ((i % SIDE) as f32) < 350.0 / 1200.0 * SIDE as f32 { Ground::Built } else { Ground::Far }).collect();
    let found = lines::lines(&p, &nowhere, &around, SIDE);
    let sure: Vec<_> = found.iter().filter(|l| !l.doubtful).collect();
    let ends = |l: &lines::Line| (l.points[0], l.points[l.points.len() - 1], l.doubtful);
    assert_eq!(sure.len(), 4, "two wires, each with its piece over the house: {:?}", found.iter().map(ends).collect::<Vec<_>>());
    assert!(sure.iter().all(|l| l.covering), "a model draws what was behind them");
    for l in &sure {
        for q in &l.points {
            let (x, y) = (q.x as f32 * 1200.0, q.y as f32 * 800.0);
            assert!([150.0f32, 260.0].iter().any(|s| (wire(x, *s) - y).abs() < 4.0), "on its wire: {x} {y}");
        }
    }
    assert!(sure.iter().any(|l| l.points.iter().any(|q| q.x < 0.02)), "right across the house");
    // without knowing what is where, only the sky is searched
    assert!(lines::lines(&p, &nowhere, &[], SIDE).is_empty());
}

#[test]
fn furrows_waves_and_walls_are_no_wires() {
    let nowhere = [-3.0; SIDE * SIDE];
    let look = |at: &dyn Fn(f32, f32) -> f32, g: Ground| {
        let rgba = picture(1200, 800, at);
        lines::lines(&Picture::new(1200, 800, &rgba).unwrap(), &nowhere, &ground(1.0, g, g), SIDE)
    };
    let soft = |x: f32, y: f32| 120.0 + noise(x, y) + 14.0 * (-((y - 300.0 - x * 0.1 - 6.0 * (x / 60.0).sin()) / 5.0).powi(2)).exp();
    assert!(look(&soft, Ground::Near).is_empty(), "a mown edge");
    let hard = |x: f32, y: f32| if (y - 300.0 - x * 0.1).abs() < 1.5 { 20.0 } else { 120.0 + noise(x, y) };
    assert!(look(&hard, Ground::Never).is_empty(), "a wave");
    let boards = |x: f32, y: f32| if (y as i32) % 40 < 3 { 60.0 } else { 180.0 + noise(x, y) };
    assert!(look(&boards, Ground::Built).is_empty(), "boards of a wall");
    // one line on a house may be a wire: offered, not ticked
    let one = look(&hard, Ground::Built);
    assert!(one.len() == 1 && one[0].doubtful, "{one:?}");
}

/// `rgba` as a photo's light, `k` times as large.
fn light(w: usize, h: usize, at: impl Fn(f32, f32) -> f32) -> Rgb32f {
    Rgb32f::from_fn(w, h, |x, y| [(at(x as f32 + 0.5, y as f32 + 0.5).clamp(0.0, 255.0) / 255.0).powf(2.2); 3])
}

#[test]
fn a_wire_goes_out_of_the_sky_without_a_model_and_the_sky_keeps_its_grain() {
    let (w, h) = (4200, 1400);
    let even = |x: f32, y: f32| 150.0 + 60.0 * y / h as f32 + noise(x, y);
    let wire = |x: f32| 300.0 + 0.12 * x;
    let src = light(w, h, |x, y| if (y - wire(x)).abs() < 4.0 { 30.0 } else { even(x, y) });
    let s = DevelopSettings::default();
    let sel = chosen(1536, 512, |u, v| (v * h as f64 - f64::from(wire((u * w as f64) as f32))).abs() < 12.0);
    let mut r = Removal::each(&src, &s, &frame(&src, &s), vec![Thing { chosen: sel, fill: Fill::Sky }], 0).unwrap();
    assert!(r.next_step().is_none() && r.progress() == 1.0);
    assert_eq!(r.count(), (1, 1));
    let made = r.made();
    assert!(made.len() == 1 && made[0].patches.len() > 3, "one thing, in pieces");
    assert!(made[0].patches.iter().all(|p| p.made_on == w && p.attempt == BLENDED), "at the photo's own size");
    let out = shown(&src, &made);
    let (mut far, mut grain) = (0.0f32, 0.0f32);
    for x in (0..w).step_by(3) {
        for y in -14..=14 {
            let y = (wire(x as f32) + y as f32) as usize;
            let now = out.get(x, y)[1].max(0.0).powf(1.0 / 2.2) * 255.0;
            let sky = even(x as f32 + 0.5, y as f32 + 0.5) - noise(x as f32 + 0.5, y as f32 + 0.5);
            far = far.max((now - sky).abs());
            grain += (now - sky).abs() / (29.0 * (w as f32 / 3.0));
        }
    }
    assert!(far < 9.0, "nothing of the wire is left: {far}");
    assert!(grain > 0.7, "not a smooth streak: {grain}");
    // the file holds all pieces, and little more than them
    let bytes = removal::encode(&made[0].patches);
    assert_eq!(removal::decode(&bytes).unwrap().len(), made[0].patches.len());
    assert!(bytes.len() < 1_500_000, "{}", bytes.len());
    for cut in [9, 20, bytes.len() / 2, bytes.len() - 1] {
        assert!(removal::decode(&bytes[..cut]).is_none());
    }
}

#[test]
fn a_mast_in_front_of_the_sky_stays_whole() {
    let (w, h) = (1500, 1000);
    let mast = |x: f32| (x - 700.0).abs() < 25.0;
    let src = light(w, h, |x, y| if mast(x) { 60.0 } else if (y - 400.0).abs() < 4.0 { 30.0 } else { 200.0 + noise(x, y) });
    let s = DevelopSettings::default();
    let sel = chosen(1500, 1000, |_, v| (v * 1000.0 - 400.0).abs() < 9.0);
    let r = Removal::each(&src, &s, &frame(&src, &s), vec![Thing { chosen: sel, fill: Fill::Sky }], 0).unwrap();
    let out = shown(&src, &r.made());
    let grey = |x: usize, y: usize| out.get(x, y)[1].max(0.0).powf(1.0 / 2.2) * 255.0;
    for x in (0..w).step_by(5) {
        let far = (x as f32 - 700.0).abs();
        if far < 25.0 {
            assert!((grey(x, 400) - 60.0).abs() < 4.0, "the mast at {x}: {}", grey(x, 400));
        } else if far > 60.0 {
            assert!(grey(x, 400) > 185.0, "the sky at {x}: {}", grey(x, 400));
        }
    }
}

#[test]
fn where_wires_cross_and_carry_something_nothing_stays_behind() {
    // two wires and a rod from one to the other with a clamp, whose rim wasn't found as part of it
    let (w, h) = (1500, 1000);
    let ways = [((0.0, 380.0), (1500.0, 460.0)), ((0.0, 560.0), (1500.0, 420.0)), ((700.0, 418.0), (760.0, 488.0))];
    let far = |x: f32, y: f32, i: usize| to_line(x, y, ways[i].0, ways[i].1);
    let clamp = |x: f32, y: f32| (x - 730.0).hypot(y - 453.0);
    let even = |y: f32| 190.0 + 20.0 * y / h as f32;
    let src = light(w, h, |x, y| {
        let c = (0..3).map(|i| cover(far(x, y, i), 7.0)).fold(cover(clamp(x, y), 34.0), f32::max);
        (even(y) + noise(x, y)) * (1.0 - c) + 30.0 * c
    });
    let s = DevelopSettings::default();
    let part = |i: usize, x: f32, y: f32| far(x, y, i) < 9.0 || i == 2 && clamp(x, y) < 14.0;
    let found: Vec<Found> = (0..3)
        .map(|i| Found { area: Area::of((w, h), [0, 0, w, h], |x, y| part(i, x as f32, y as f32)).unwrap(), stays: None, fill: Fill::Sky })
        .collect();
    // (each place is one line's only, so they meet in seams)
    let things = apart(&found, &chosen(w, h, |u, v| (0..3).any(|i| part(i, (u * w as f64) as f32, (v * h as f64) as f32))));
    assert_eq!(things.len(), 3);
    let out = shown(&src, &Removal::each(&src, &s, &frame(&src, &s), things, 0).unwrap().made());
    for y in 300..650 {
        for x in 100..1400 {
            let now = out.get(x, y)[1].max(0.0).powf(1.0 / 2.2) * 255.0;
            assert!((now - even(y as f32)).abs() < 14.0, "({x}, {y}): {now}");
        }
    }
}

fn found(b: [usize; 4], fill: Fill) -> Found {
    Found { area: Area::of((400, 300), b, |_, _| true).unwrap(), stays: None, fill }
}

#[test]
fn chosen_things_are_told_apart_and_what_is_painted_goes_with_its_neighbour() {
    let two = [found([50, 100, 80, 200], Fill::Model), found([80, 100, 120, 220], Fill::Model), found([0, 20, 400, 26], Fill::Sky)];
    let mut sel = Selection { width: 400, height: 300, data: vec![0; 120_000] };
    let mut put = |b: [usize; 4], v: u8| (b[1]..b[3]).for_each(|y| (b[0]..b[2]).for_each(|x| sel.data[y * 400 + x] = v));
    for f in &two {
        put(f.area.rect(), 255);
    }
    // painted at the second one's side, and somewhere else; the head of the first is rubbed out
    put([120, 150, 140, 170], 255);
    put([300, 200, 320, 220], 255);
    put([50, 100, 80, 130], 0);
    let out = apart(&two, &sel);
    assert_eq!(out.len(), 4, "side by side, but not one");
    let at = |x: usize, y: usize| out.iter().filter(|t| t.chosen.data[y * 400 + x] > 0).collect::<Vec<_>>();
    assert!(at(60, 110).is_empty() && at(60, 150).len() == 1);
    assert_eq!(at(130, 160), at(100, 160), "goes with the one it touches");
    assert_eq!((at(310, 210).len(), at(310, 210)[0].fill), (1, Fill::Model));
    assert_eq!(at(200, 22)[0].fill, Fill::Sky);
    let sizes: Vec<usize> = out.iter().map(|t| t.chosen.data.iter().filter(|v| **v > 0).count()).collect();
    assert!(sizes.is_sorted());
}

#[test]
fn stopped_halfway_what_is_done_can_be_kept_as_one_step() {
    let src = meadow(1600, 1000, |u, v| (0.2..0.24).contains(&u) && (0.4..0.5).contains(&v) || (0.7..0.76).contains(&u) && (0.4..0.55).contains(&v));
    let (mut s, id, d) = library("found", &src);
    let whole = |b: [usize; 4]| Found { area: Area::of((800, 500), b, |_, _| true).unwrap(), stays: None, fill: Fill::Model };
    let two = [whole([155, 194, 197, 256]), whole([554, 194, 614, 281])];
    let mut sel = two[0].area.selection();
    sel.data.iter_mut().zip(two[1].area.selection().data).for_each(|(a, b)| *a = (*a).max(b));
    let steps = s.undo.len();
    let mut r = s.start_removing_found(id, &two, &sel).unwrap().start().unwrap();
    assert_eq!(r.count(), (0, 2));
    let step = r.next_step().unwrap();
    r.answer(&model(&step)).unwrap();
    // (the second one is begun, and left)
    r.next_step().unwrap();
    assert_eq!(r.count(), (1, 2));
    assert_eq!(s.keep_removed(id, r.made(), None).unwrap(), [0]);
    let mut r = s.start_removing_found(id, &two[1..], &two[1].area.selection()).unwrap().start().unwrap();
    run(&mut r);
    s.keep_removed(id, r.made(), None).unwrap();
    assert_eq!((s.undo.len(), s.develop_of(id).unwrap().spots.len()), (steps + 2, 2));
    assert!(s.removed_by_model(id, 0) && !s.removed_by_model(id, 5));
    let _ = std::fs::remove_dir_all(d);
}

#[test]
fn a_line_removed_on_the_preview_is_carried_across_the_original_without_a_model() {
    let at = |k: f32| move |x: f32, y: f32| if (y / k - 100.0 - 0.1 * x / k).abs() < 1.2 { 40.0 } else { 190.0 + noise(x, y) };
    let (small, src) = (light(800, 500, at(1.0)), light(2400, 1500, at(3.0)));
    let (mut s, id, d) = library("line", &small);
    let sel = chosen(800, 500, |u, v| (v * 500.0 - 100.0 - 80.0 * u).abs() < 4.0);
    let area = Area::of((800, 500), [0, 0, 800, 500], |x, y| sel.data[y * 800 + x] > 0).unwrap();
    let f = [Found { area, stays: None, fill: Fill::Sky }];
    let r = s.start_removing_found(id, &f, &sel).unwrap().start().unwrap();
    s.keep_removed(id, r.made(), None).unwrap();
    assert!(!s.removed_by_model(id, 0));
    let was = s.develop_of(id).unwrap().spots[0].patch.clone().unwrap();
    save(&d.join("a.png"), &src);
    s.execute("photo.reload", &serde_json::json!({"ids": [id.0]})).unwrap();
    assert_eq!(s.coarse_removals(id), [0]);
    let mut r = s.start_removal_again(id, 0).unwrap().start().unwrap();
    assert!(r.next_step().is_none());
    let made = r.made();
    assert!(made.len() == 1 && made[0].patches.iter().all(|p| p.made_on == 2400));
    assert!(s.keep_refined(id, vec![(was, made[0].patches.clone())]).unwrap() && s.coarse_removals(id).is_empty());
    // another way: with the model
    let area = s.removed_area(id, 0, 800, 500).unwrap();
    let mut r = s.start_removal(id, &area, BLENDED + 1, Some(0)).unwrap().start().unwrap();
    assert!(run(&mut r) > 0);
    s.keep_removed(id, r.made(), Some(0)).unwrap();
    assert!(s.removed_by_model(id, 0));
    let _ = std::fs::remove_dir_all(d);
}
