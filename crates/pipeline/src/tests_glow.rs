//! Glow and Halation: light around lamps, the same whatever part or size of the photo is drawn.

use lightcraft_develop::{BrushStroke, DevelopSettings, MaskComponent, MaskOp, MaskShape, SegMask, Spot, SpotMode, apply_partial, clear_area, extract_groups, SettingsGroup, controls};
use lightcraft_geom::Point;
use lightcraft_raster::{Rgb32f, Rgba8};

use crate::{PixelWindow, RenderRequest, SourceInfo, render};

const W: usize = 960;
const H: usize = 640;
const LAMP: (usize, usize) = (300, 260);

/// A dark street with one lamp and a white wall on the right.
fn street() -> Rgb32f {
    Rgb32f::from_fn(W, H, |x, y| {
        let d = (x as f32 - LAMP.0 as f32).hypot(y as f32 - LAMP.1 as f32);
        if d < 14.0 {
            [1.0, 0.95, 0.8]
        } else if x > 700 {
            [0.62, 0.62, 0.62]
        } else {
            [0.02, 0.02, 0.03]
        }
    })
}

fn with(glow: f64, halation: f64) -> DevelopSettings {
    let mut s = DevelopSettings::default();
    (s.effects.glow, s.effects.halation) = (glow, halation);
    s
}

fn draw(src: &Rgb32f, s: &DevelopSettings, req: &RenderRequest) -> Rgba8 {
    render(src, &SourceInfo::default(), s, req).image
}

fn at(i: &Rgba8, x: usize, y: usize) -> [i32; 3] {
    let p = i.get(x, y);
    [p[0] as i32, p[1] as i32, p[2] as i32]
}

#[test]
fn glow_spreads_a_lamps_light_and_fades_with_the_distance() {
    let src = street();
    let full = RenderRequest::fit(W, H);
    let (off, on) = (draw(&src, &with(0.0, 0.0), &full), draw(&src, &with(60.0, 0.0), &full));
    let gain = |x: usize| at(&on, x, LAMP.1)[1] - at(&off, x, LAMP.1)[1];
    let (near, far) = (gain(LAMP.0 + 24), gain(LAMP.0 + 120));
    assert!(near > 30, "next to the lamp: {near}");
    assert!(far > 0 && far < near / 2, "farther away: {far} of {near}");
    // the lamp's own warm colour, not a grey haze
    let p = at(&on, LAMP.0 + 24, LAMP.1);
    assert!(p[0] > p[2] + 4, "{p:?}");
    assert_eq!(draw(&src, &with(0.0, 0.0), &full).data, draw(&src, &DevelopSettings::default(), &full).data);
}

#[test]
fn halation_turns_the_edge_red_and_leaves_lamps_and_walls_alone() {
    let src = street();
    let full = RenderRequest::fit(W, H);
    let (off, on) = (draw(&src, &with(0.0, 0.0), &full), draw(&src, &with(0.0, 80.0), &full));
    let p = at(&on, LAMP.0 + 18, LAMP.1);
    assert!(p[0] > p[1] + 30 && p[1] > p[2], "beside the lamp: {p:?}");
    for (name, x) in [("lamp", LAMP.0), ("wall", 860)] {
        let (a, b) = (at(&off, x, LAMP.1), at(&on, x, LAMP.1));
        assert!(a.iter().zip(&b).all(|(a, b)| (a - b).abs() <= 2), "{name}: {a:?} {b:?}");
    }
}

#[test]
fn a_zoomed_view_and_a_small_preview_show_the_same_light() {
    let src = street();
    let s = with(70.0, 60.0);
    let full = draw(&src, &s, &RenderRequest::fit(W, H));
    // the lamp itself lies outside this window
    let win = PixelWindow { x: 330, y: 200, w: 200, h: 130 };
    let zoom = draw(&src, &s, &RenderRequest { window: Some(win), ..RenderRequest::fit(W, H) });
    for y in 0..win.h {
        for x in 0..win.w {
            let (a, b) = (at(&full, win.x + x, win.y + y), at(&zoom, x, y));
            assert!(a.iter().zip(&b).all(|(a, b)| (a - b).abs() <= 1), "{x},{y}: {a:?} {b:?}");
        }
    }
    let small = draw(&src, &s, &RenderRequest::fit(W / 4, H / 4));
    for dx in [48, 96, 200] {
        let (a, b) = (at(&full, LAMP.0 + dx, LAMP.1), at(&small, (LAMP.0 + dx) / 4, LAMP.1 / 4));
        assert!(a.iter().zip(&b).all(|(a, b)| (a - b).abs() <= 4), "{dx}: {a:?} {b:?}");
    }
}

#[test]
fn a_lamp_taken_out_of_the_photo_gives_no_light() {
    let src = street();
    let mut s = with(80.0, 80.0);
    let lit = draw(&src, &s, &RenderRequest::fit(W, H));
    s.spots.push(Spot {
        mode: SpotMode::Clone,
        points: vec![Point::new(LAMP.0 as f64 / W as f64, LAMP.1 as f64 / H as f64)],
        size: 0.06,
        feather: 0.0,
        opacity: 100.0,
        source_offset: Some(Point::new(0.0, 0.25)),
        patch: None,
    });
    let dark = draw(&src, &s, &RenderRequest::fit(W, H));
    let plain = draw(&src, &with(0.0, 0.0), &RenderRequest::fit(W, H));
    let p = (LAMP.0 + 70, LAMP.1);
    assert!(at(&lit, p.0, p.1)[0] > at(&plain, p.0, p.1)[0] + 5);
    assert!((at(&dark, p.0, p.1)[0] - at(&plain, p.0, p.1)[0]).abs() <= 1);
}

#[test]
fn broken_pixels_and_values_stay_where_they_are() {
    let mut src = street();
    src.data[LAMP.1 * W + 500] = [f32::NAN, f32::INFINITY, 0.1];
    let on = draw(&src, &with(100.0, 100.0), &RenderRequest::fit(W, H));
    let clean = draw(&street(), &with(100.0, 100.0), &RenderRequest::fit(W, H));
    let far = |i: &Rgba8| at(i, 500, 600);
    assert!(far(&on).iter().zip(&far(&clean)).all(|(a, b)| (a - b).abs() <= 1), "{:?} {:?}", far(&on), far(&clean));
    let full = RenderRequest::fit(W, H);
    assert_eq!(draw(&street(), &with(f64::NAN, f64::NAN), &full).data, draw(&street(), &with(0.0, 0.0), &full).data);
}

#[test]
fn an_edit_without_them_is_stored_as_before_and_a_paste_switches_them_off() {
    let json = with(0.0, 0.0).to_json();
    assert_eq!(json["effects"].as_object().unwrap().keys().collect::<Vec<_>>().len(), 3, "{}", json["effects"]);
    assert!(json.get("glow_clear").is_none());
    let kept = DevelopSettings::from_json(&with(35.0, 20.0).to_json()).unwrap();
    assert_eq!((kept.effects.glow, kept.effects.halation), (35.0, 20.0));
    let copied = extract_groups(&with(0.0, 0.0), &[SettingsGroup::Effects]);
    let pasted = apply_partial(&kept, &copied, 1.0);
    assert_eq!((pasted.effects.glow, pasted.effects.halation), (0.0, 0.0));
    let mut s = DevelopSettings::default();
    assert!(controls::set(&mut s, "effects.glow", 140.0) && controls::set(&mut s, "effects.halation", 12.0));
    assert_eq!((s.effects.glow, s.effects.halation), (100.0, 12.0));
}

/// Somebody standing beside the lamp: a square of 0.32..0.52 by 0.25..0.75 of the photo.
fn somebody() -> SegMask {
    let n = 128;
    let on = |i: usize, a: f64, b: f64| (a..b).contains(&((i as f64 + 0.5) / n as f64));
    let logits: Vec<f32> = (0..n * n).map(|i| if on(i % n, 0.32, 0.52) && on(i / n, 0.25, 0.75) { 9.0 } else { -9.0 }).collect();
    SegMask::from_logits(n, &logits)
}

fn cleared(clear: f64) -> DevelopSettings {
    let mut s = with(70.0, 60.0);
    s.effects.clear = clear;
    s.glow_clear = clear_area::area(vec![clear_area::subject(Some(somebody()))]);
    s
}

const INSIDE: (usize, usize) = (400, 260);

#[test]
fn the_subject_is_kept_clear_and_the_light_around_it_stays() {
    let src = street();
    let full = RenderRequest::fit(W, H);
    let [off, lit, half, clear] = [with(0.0, 0.0), with(70.0, 60.0), cleared(50.0), cleared(100.0)].map(|s| draw(&src, &s, &full));
    let sum = |i: &Rgba8, (x, y): (usize, usize)| at(i, x, y).iter().sum::<i32>();
    assert!(sum(&lit, INSIDE) > sum(&off, INSIDE) + 30, "there is a haze to take away");
    assert!((sum(&clear, INSIDE) - sum(&off, INSIDE)).abs() <= 3, "{} {}", sum(&clear, INSIDE), sum(&off, INSIDE));
    assert!(sum(&half, INSIDE) > sum(&clear, INSIDE) && sum(&half, INSIDE) < sum(&lit, INSIDE));
    for p in [(LAMP.0 - 40, LAMP.1), (560, 260), (400, 60)] {
        assert_eq!(at(&lit, p.0, p.1), at(&clear, p.0, p.1), "outside, {p:?}");
    }
    // no step along the edge: the light comes back over a band, not from one pixel to the next
    let row: Vec<i32> = (300..360).map(|x| sum(&clear, (x, 300)) - sum(&off, (x, 300))).collect();
    let step = row.windows(2).map(|w| (w[1] - w[0]).abs()).max().unwrap();
    assert!(step < row[0] / 3, "{step} of {row:?}");
    // a rim of light stays inside the outline (x 307)
    assert!(row[9] > row[0] / 3, "{row:?}");
}

#[test]
fn what_stays_clear_is_the_same_in_a_window_and_a_small_preview() {
    let src = street();
    let s = cleared(100.0);
    let full = draw(&src, &s, &RenderRequest::fit(W, H));
    let win = PixelWindow { x: 280, y: 200, w: 200, h: 130 };
    let zoom = draw(&src, &s, &RenderRequest { window: Some(win), ..RenderRequest::fit(W, H) });
    for y in 0..win.h {
        for x in 0..win.w {
            let (a, b) = (at(&full, win.x + x, win.y + y), at(&zoom, x, y));
            assert!(a.iter().zip(&b).all(|(a, b)| (a - b).abs() <= 1), "{x},{y}: {a:?} {b:?}");
        }
    }
    let small = draw(&src, &s, &RenderRequest::fit(W / 4, H / 4));
    for x in [360, 400, 460, 500, 560] {
        let (a, b) = (at(&full, x, 260), at(&small, x / 4, 65));
        assert!(a.iter().zip(&b).all(|(a, b)| (a - b).abs() <= 6), "{x}: {a:?} {b:?}");
    }
}

#[test]
fn parts_are_added_and_left_out_and_nothing_clear_changes_nothing() {
    let src = street();
    let full = RenderRequest::fit(W, H);
    let lit = draw(&src, &with(70.0, 60.0), &full);
    let part = |op, shape| MaskComponent { name: None, op, invert: false, hidden: false, shape };
    let stroke = |x: f64, y: f64| MaskShape::Brush { strokes: vec![BrushStroke { points: vec![Point::new(x, y)], size: 0.08, feather: 0.0, flow: 100.0, density: 100.0, spread: true, ..Default::default() }] };
    // painted out of the subject, and something else added
    let mut s = cleared(100.0);
    s.glow_clear.as_mut().unwrap().components.extend([part(MaskOp::Subtract, stroke(0.42, 0.40)), part(MaskOp::Add, stroke(0.20, 0.40))]);
    let i = draw(&src, &s, &full);
    assert_eq!(at(&i, 403, 256), at(&lit, 403, 256));
    assert!(at(&i, 192, 256)[0] < at(&lit, 192, 256)[0]);
    // the subject taken away: what is only left out of nothing is nothing
    let mut s = cleared(100.0);
    let area = s.glow_clear.as_mut().unwrap();
    area.components[0].hidden = true;
    area.components.push(part(MaskOp::Subtract, stroke(0.42, 0.40)));
    assert_eq!(draw(&src, &s, &full).data, lit.data);
    // nobody was found, or nobody looked
    for area in [None, clear_area::area(vec![clear_area::subject(None)])] {
        let s = DevelopSettings { glow_clear: area, ..cleared(100.0) };
        assert_eq!(draw(&src, &s, &full).data, lit.data);
    }
    // and without the two sliders there is no light to take away
    let mut s = cleared(100.0);
    (s.effects.glow, s.effects.halation) = (0.0, 0.0);
    assert_eq!(draw(&src, &s, &full).data, draw(&src, &with(0.0, 0.0), &full).data);
}

#[test]
fn what_stays_clear_is_kept_as_a_list_and_copied_with_the_effects() {
    let s = cleared(80.0);
    let json = s.to_json();
    assert_eq!((json["effects"]["clear"].as_f64(), json["glow_clear"].as_array().map(Vec::len)), (Some(80.0), Some(1)));
    assert!(json["glow_clear"][0]["shape"]["seg"]["data"].is_string());
    assert_eq!(DevelopSettings::from_json(&json).unwrap(), s);
    let mut grids = 0;
    s.visit_seg_masks(&mut |_| grids += 1);
    assert_eq!(grids, 1);
    let plain = DevelopSettings::default();
    let on = apply_partial(&plain, &extract_groups(&s, &[SettingsGroup::Effects]), 1.0);
    assert_eq!((on.effects, &on.glow_clear), (s.effects, &s.glow_clear));
    assert_eq!(apply_partial(&s, &extract_groups(&plain, &[SettingsGroup::Effects]), 1.0).glow_clear, None);
    assert_eq!(apply_partial(&s, &extract_groups(&plain, &[SettingsGroup::Light]), 1.0).glow_clear, s.glow_clear);
    // chosen, then the slider back to 0: nothing to copy
    assert_eq!(extract_groups(&cleared(0.0), &[SettingsGroup::Effects])["glow_clear"], serde_json::json!([]));
}
