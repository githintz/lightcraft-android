//! The phone app's mask shapes on the GPU as on the CPU.

use lightcraft_develop::{BrushStroke, DevelopSettings, LocalAdjustments, Mask, MaskComponent, MaskOp, MaskShape};
use lightcraft_geom::Point;
use lightcraft_pipeline::{MaskView, Overlay, RenderRequest, SourceInfo, render};
use lightcraft_raster::{Rgb32f, Rgba8};

fn mean_abs_diff(a: &Rgba8, b: &Rgba8) -> f64 {
    let sum: u64 = a.data.iter().zip(&b.data).map(|(p, q)| (0..3).map(|c| p[c].abs_diff(q[c]) as u64).sum::<u64>()).sum();
    sum as f64 / (a.data.len() * 3) as f64
}

fn part(op: MaskOp, shape: MaskShape) -> MaskComponent {
    MaskComponent { hidden: false, name: None, op, invert: false, shape }
}

fn mask(id: u32, components: Vec<MaskComponent>, adjust: LocalAdjustments) -> Mask {
    Mask { id, components, adjust, ..Default::default() }
}

fn colours(samples: Vec<[f64; 3]>, area: Option<[[f64; 3]; 2]>, hue_first: bool) -> MaskShape {
    MaskShape::ColorRange { samples, refine: 30.0, area, picked: vec![], hue_first }
}

/// The largest mean difference between the two renders (8-bit steps) this file allows.
fn same(name: &str, src: &std::sync::Arc<Rgb32f>, info: &SourceInfo, s: &DevelopSettings, req: &RenderRequest) {
    let cpu = render(src, info, s, req).image;
    let gpu = lightcraft_gpu::render(src, info, s, req, None).unwrap_or_else(|| panic!("{name}: {:?}", lightcraft_gpu::last_fallback())).image;
    let d = mean_abs_diff(&cpu, &gpu);
    assert!(d < 0.5, "{name}: GPU differs from the CPU by {d:.3} LSB");
    let plain = render(src, info, &DevelopSettings { masks: vec![], ..s.clone() }, req).image;
    if !s.masks.is_empty() && matches!(req.overlay, Overlay::None) {
        assert!(mean_abs_diff(&cpu, &plain) > 0.2, "{name}: the masks change the picture");
    }
}

#[test]
fn the_phones_masks_match() {
    if !lightcraft_gpu::available() {
        lightcraft_testkit::skip!(Gpu, "no GPU adapter ({})", lightcraft_gpu::unavailable_reason().unwrap_or_default());
        return;
    }
    let src = std::sync::Arc::new(lightcraft_scenes::demo_library()[3].render(640, 426));
    let raw = SourceInfo { raw: true, ..Default::default() };
    let lum = |lo, hi, lo_feather, hi_feather, ranked| MaskShape::LuminanceRange { lo, hi, lo_feather, hi_feather, picked: vec![], ranked, ranks: None };
    let stroke = |pts: &[(f64, f64)], feather, flow, auto_mask, erase| BrushStroke {
        points: pts.iter().map(|p| Point::new(p.0, p.1)).collect(),
        size: 0.06,
        feather,
        flow,
        auto_mask,
        erase,
        spread: true,
        ..Default::default()
    };
    let req = RenderRequest::fit(640, 640);
    // a colour of the photo, picked as the phone picks it
    let plain = DevelopSettings::default();
    let hue = lightcraft_pipeline::picked_color(&src, &raw, &plain, &req, Point::new(0.3, 0.7), true).unwrap_or_default();
    let expose = LocalAdjustments { exposure: 1.0, saturation: -40.0, ..Default::default() };
    let hidden = MaskComponent {
        hidden: true,
        ..part(MaskOp::Subtract, MaskShape::Radial { center: Point::new(0.5, 0.5), rx: 0.4, ry: 0.4, angle: 0.0, feather: 50.0, invert: false })
    };
    let cases = [
        ("a range by rank", vec![mask(1, vec![part(MaskOp::Add, lum(0.2, 0.35, 0.1, 0.15, true))], expose.clone())]),
        ("two ranges by rank", vec![
            mask(1, vec![part(MaskOp::Add, lum(0.7, 1.0, 0.1, 0.1, true))], expose.clone()),
            mask(2, vec![part(MaskOp::Add, lum(0.0, 0.3, 0.1, 0.1, true)), part(MaskOp::Add, lum(0.5, 0.6, 0.1, 0.1, false))], expose.clone()),
        ]),
        ("a colour by hue first", vec![mask(1, vec![part(MaskOp::Add, colours(vec![hue], None, true))], expose.clone())]),
        ("an area's colours", vec![mask(1, vec![part(MaskOp::Add, colours(vec![], Some([[0.3, -0.05, -0.1], [0.8, 0.06, 0.1]]), false))], expose.clone())]),
        ("an area's colours by hue first", vec![mask(
            1,
            vec![part(MaskOp::Add, colours(vec![hue], Some([[0.3, -0.05, -0.1], [0.6, 0.02, 0.0]]), true))],
            expose.clone(),
        )]),
        ("a hidden part", vec![mask(1, vec![part(MaskOp::Add, lum(0.3, 0.9, 0.1, 0.1, false)), hidden], expose.clone())]),
        ("the soft brush", vec![mask(
            1,
            vec![part(
                MaskOp::Add,
                MaskShape::Brush {
                    strokes: vec![
                        stroke(&[(0.15, 0.8), (0.7, 0.85)], 100.0, 50.0, false, false),
                        stroke(&[(0.25, 0.4), (0.4, 0.75)], 43.0, 100.0, true, false),
                        stroke(&[(0.6, 0.8)], 0.0, 100.0, false, true),
                    ],
                },
            )],
            expose,
        )]),
    ];
    for (name, masks) in cases {
        same(name, &src, &raw, &DevelopSettings { masks: masks.clone(), ..Default::default() }, &req);
        for view in [MaskView::Tint, MaskView::ImageOnBw] {
            let req = RenderRequest { overlay: Overlay::Mask { id: 1, view, color: [230, 30, 40], opacity: 50 }, ..RenderRequest::fit(640, 640) };
            same(&format!("{name}, {}", view.name()), &src, &raw, &DevelopSettings { masks: masks.clone(), ..Default::default() }, &req);
        }
    }
}

/// Edits from before process V31 keep the app's own Whites ([`lightcraft_pipeline::light_v3::LightOps`] then holds
/// three operators), Shadows and Dehaze: on a raw with its camera's curve, on its preview and on a JPEG.
#[test]
fn edits_from_before_v31_match() {
    if !lightcraft_gpu::available() {
        lightcraft_testkit::skip!(Gpu, "no GPU adapter ({})", lightcraft_gpu::unavailable_reason().unwrap_or_default());
        return;
    }
    let src = std::sync::Arc::new(lightcraft_scenes::demo_library()[3].render(640, 426));
    let req = RenderRequest::fit(640, 640);
    let raw = SourceInfo { raw: true, camera_tone: lightcraft_pipeline::tone::default_raw_camera_tone(), ..Default::default() };
    assert!(raw.camera_tone.is_some());
    let stand_in = SourceInfo { camera_white: Some((5200.0, 4.0)), ..Default::default() };
    for (name, info) in [("raw", raw), ("preview", stand_in), ("jpeg", SourceInfo::default())] {
        for process in [7, 13] {
            for (whites, contrast, blacks) in [(54.0, -7.0, -41.0), (-40.0, 30.0, 34.0), (30.0, 0.0, 0.0)] {
                let mut s = DevelopSettings { process: lightcraft_develop::ProcessVersion(process), ..Default::default() };
                (s.light.whites, s.light.contrast, s.light.blacks, s.light.shadows, s.effects.dehaze) = (whites, contrast, blacks, 60.0, 15.0);
                same(&format!("{name}, process {process}, Whites {whites}"), &src, &info, &s, &req);
            }
        }
    }
}
