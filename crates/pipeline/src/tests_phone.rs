//! What a phone edits before the raw itself is there: the camera's own picture of it ([`crate::camera_white`],
//! [`SourceInfo::stands_for_raw`]).

use super::*;
use crate::light_v3::LightOps;
use lightcraft_color::transfer::{linear_to_srgb, srgb_to_linear};
use lightcraft_develop::{DevelopSettings, Process};

/// A Kelvin white balance (a preset made on a raw) on a picture edited relative to its as-shot white: never a blue
/// cast read off the wrong scale. Nothing changes when the camera's white isn't known or is the same one; otherwise
/// a JPEG turns the way and about as far as the raw does, and neither gets brighter.
#[test]
fn a_kelvin_white_balance_on_a_rendered_picture_is_the_change_from_the_cameras_white() {
    use crate::local::{effective_wb, wb_matrix_for};
    use lightcraft_develop::{WbMode, WbScale};
    let set = |t: f64, tint: f64| {
        let mut s = DevelopSettings::default();
        (s.wb.mode, s.wb.temp, s.wb.tint, s.wb.scale) = (WbMode::Custom, t, tint, WbScale::Kelvin);
        s
    };
    let grey = |m: [[f32; 3]; 3]| m.map(|r| r.iter().sum::<f32>());
    for raw in [false, true] {
        let info = |w| SourceInfo { raw, relative_wb: raw, camera_white: w, ..Default::default() };
        assert_eq!(wb_matrix_for(&info(None), &set(4850.0, 8.0)), None, "unknown: its own colours");
        assert_eq!(wb_matrix_for(&info(Some((4850.0, 8.0))), &set(4850.0, 8.0)), None, "the camera's own white");
        for (shot, to) in [(5200.0, 4850.0), (5200.0, 4000.0), (5000.0, 6500.0), (3040.0, 4850.0), (5400.0, 5400.0)] {
            let kelvin = SourceInfo { raw: true, as_shot_temp: shot, ..Default::default() };
            let want = grey(wb_matrix_for(&kelvin, &set(to, 8.0)).unwrap());
            let i = info(Some((shot, 0.0)));
            let got = grey(wb_matrix_for(&i, &set(to, 8.0)).unwrap());
            for c in [0, 2] {
                let (w, g) = ((want[c] / want[1]).log2(), (got[c] / got[1]).log2());
                assert!((w - g).abs() < 0.12 && (w * g >= 0.0 || w.abs() < 0.02), "raw {raw} {shot} -> {to} channel {c}: {w} {g}");
            }
            let y = got[0] * 0.2627 + got[1] * 0.6780 + got[2] * 0.0593;
            assert!((y - 1.0).abs() < 1e-3, "as bright: {y}");
            let (t, _) = effective_wb(&i, &set(to, 8.0));
            assert!(t == 6500.0 || (t > 6500.0) == (to > shot) || (to - shot).abs() < 400.0, "{shot} -> {to}: {t}");
        }
    }
}

/// The camera's own picture of a raw (its white is known) takes Contrast and Blacks as the raw does: the same
/// operators, on the tones the camera's curve gave it. A JPEG that is a photo of its own keeps its own curve.
#[test]
fn a_picture_standing_in_for_a_raw_takes_the_raws_contrast_and_blacks() {
    let (w, h) = (256, 8);
    let ramp = Rgb32f { width: w, height: h, data: (0..w * h).map(|i| [srgb_to_linear((i % w) as f32 / 255.0); 3]).collect() };
    let stand_in = SourceInfo { camera_white: Some((5200.0, 4.0)), ..Default::default() };
    assert!(stand_in.stands_for_raw() && !SourceInfo::default().stands_for_raw() && !SourceInfo { raw: true, ..stand_in.clone() }.stands_for_raw());
    let req = RenderRequest { depth: OutputDepth::F32Linear, ..RenderRequest::fit(w, h) };
    let row = |info: &SourceInfo, s: &DevelopSettings| -> Vec<f32> {
        let Some(DeepSamples::F32(v)) = render(&ramp, info, s, &req).deep.map(|d| d.samples) else { panic!("a float render") };
        v.chunks_exact(3).skip(w * (h / 2)).take(w).map(|p| linear_to_srgb(p[1])).collect()
    };
    let mut s = DevelopSettings::default();
    let plain = row(&stand_in, &s);
    for (contrast, blacks) in [(59.0, 0.0), (0.0, 34.0), (-7.0, -41.0)] {
        (s.light.contrast, s.light.blacks) = (contrast, blacks);
        let ops = LightOps::new(&s, &stand_in).unwrap();
        let got = row(&stand_in, &s);
        for (x, (g, p)) in got.iter().zip(&plain).enumerate() {
            let want = linear_to_srgb(ops.apply([srgb_to_linear(*p); 3], &|v| linear_to_srgb(v))[1].clamp(0.0, 1.0));
            assert!((g - want).abs() < 0.006, "contrast {contrast}, blacks {blacks}, {x}: {g} for {want}");
        }
        assert!(LightOps::new(&s, &SourceInfo::default()).is_none());
        // up to V3 it is any rendered photo
        let v3 = DevelopSettings { process: Process::V3.version(), ..s.clone() };
        assert_eq!(row(&stand_in, &v3), row(&SourceInfo::default(), &v3));
    }
}

/// Edits made in the phone app before V31 (V7 and V13) keep its own Whites, after the camera's curve and before
/// Contrast and Blacks, and about its Shadows and Dehaze; the latest process and a raw without a camera curve don't.
#[test]
fn edits_from_before_v31_keep_the_apps_whites() {
    use crate::earlier_phone;
    use crate::light_v3::applies;
    let at = |p: Process, whites: f64| {
        let mut s = DevelopSettings { process: p.version(), ..Default::default() };
        s.light.whites = whites;
        s
    };
    let stand_in = SourceInfo { camera_white: Some((5200.0, 4.0)), ..Default::default() };
    let jpeg = SourceInfo::default();
    for info in [&stand_in, &jpeg] {
        for p in [Process::V7, Process::V13] {
            let ops = LightOps::new(&at(p, 40.0), info).unwrap();
            assert!(applies(&at(p, 40.0), info) && ops.ops.len() == 1);
            // a mid-grey (118 of 255) goes up about 21 levels, black and white stay
            let shown = |v: f32| linear_to_srgb(ops.apply([srgb_to_linear(v / 255.0); 3], &|v| linear_to_srgb(v))[1]) * 255.0;
            assert!((shown(118.0) - 139.0).abs() < 3.0, "{}", shown(118.0));
            assert!(shown(0.0).abs() < 0.1 && (shown(255.0) - 255.0).abs() < 0.5);
            let mut last = -1.0;
            for v in 0..=255 {
                assert!(shown(v as f32) >= last - 1e-3, "{v}");
                last = shown(v as f32);
            }
            let down = LightOps::new(&at(p, -40.0), info).unwrap();
            assert!(down.ops[0].lut[900] < srgb_to_linear(900.0 / 1023.0));
        }
        assert!(LightOps::new(&at(Process::V7, 0.0), info).is_none() && LightOps::new(&at(Process::LATEST, 40.0), info).is_none());
    }
    // with the other two sliders set: Whites first
    let mut s = at(Process::V13, 54.0);
    (s.light.contrast, s.light.blacks) = (-7.0, -41.0);
    assert_eq!(LightOps::new(&s, &stand_in).unwrap().ops.len(), 3);
    assert!(!earlier_phone::own_whites(&s, &SourceInfo { raw: true, ..Default::default() }), "no camera curve");
    assert!(earlier_phone::shadows(&s, 0.3) > 0.4 && earlier_phone::dehaze(&s, 0.3) < 0.3 && earlier_phone::dehaze(&s, -0.3) == -0.3);
    let now = DevelopSettings::default();
    assert_eq!((earlier_phone::shadows(&now, 0.3), earlier_phone::dehaze(&now, 0.3)), (0.3, 0.3));
}
