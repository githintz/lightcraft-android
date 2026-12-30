//! What the phone's Select Subject and Select Sky find on a photo, worked out here with the same
//! two models and the same sums (`AiSelect.kt`), by a runtime in Rust (tract, MIT/Apache-2.0).
//! The models aren't part of LightCraft: whoever runs the program gets them, as the phone does.
//! U²-Netp is Apache-2.0 (rembg's export), PP-MobileSeg Apache-2.0 (PaddleSeg).

use std::path::Path;

use lightcraft_develop::SegMask;
use tract_onnx::prelude::*;

/// Long edge of the picture the models read ([`lightcraft_android::MobileSession::render_segment_input`]).
pub const INPUT_EDGE: u32 = 512;

const MEAN: [f32; 3] = [0.485, 0.456, 0.406];
const STD: [f32; 3] = [0.229, 0.224, 0.225];
/// PP-MobileSeg's classes (ADE20K) and the sky's place among them.
const CLASSES: usize = 150;
const SKY: usize = 2;

/// Display sRGB, 4 bytes a pixel (R, G, B, A), row by row.
pub struct Picture<'a> {
    pub width: usize,
    pub height: usize,
    pub rgba: &'a [u8],
}

/// `kind` ("subject" or "sky") on `picture`, over all of it.
pub fn find(kind: &str, model: &Path, picture: &Picture) -> Result<SegMask, String> {
    let fail = |e: TractError| format!("the model for `{kind}` doesn't run: {e}");
    match kind {
        "subject" => {
            let side = 320;
            let p = run(model, side, planes(picture, side, true)).map_err(fail)?;
            subject(side, &p)
        }
        "sky" => {
            let side = 512;
            let p = run(model, side, planes(picture, side, false)).map_err(fail)?;
            sky(side, &p)
        }
        _ => Err(format!("there is no model for `{kind}`")),
    }
}

/// The model's first answer to `input`, `side × side` in three planes.
fn run(model: &Path, side: usize, input: Vec<f32>) -> TractResult<Vec<f32>> {
    let mut m = tract_onnx::onnx().model_for_path(model)?;
    m.set_input_fact(0, f32::fact([1, 3, side, side]).into())?;
    let first = m.outputs[0];
    m.select_output_outlets(&[first])?;
    let m = m.into_optimized()?.into_runnable()?;
    let out = m.run(tvec!(Tensor::from_shape(&[1, 3, side, side], &input)?.into()))?;
    Ok(out[0].to_plain_array_view::<f32>()?.iter().copied().collect())
}

/// `picture` stretched to `size × size`, ImageNet-normalized planes; `max_divide`: divided by the
/// picture's brightest value first (U²-Net's way).
fn planes(picture: &Picture, size: usize, max_divide: bool) -> Vec<f32> {
    let n = size * size;
    let near = |i: usize, of: usize| (((i as f32 + 0.5) * of as f32 / size as f32) as usize).min(of - 1);
    let mut out = vec![0.0f32; 3 * n];
    let mut top = 0.0f32;
    for y in 0..size {
        let row = near(y, picture.height) * picture.width;
        for x in 0..size {
            let o = (row + near(x, picture.width)) * 4;
            for c in 0..3 {
                let v = f32::from(picture.rgba[o + c]);
                out[c * n + y * size + x] = v;
                top = top.max(v);
            }
        }
    }
    let div = if max_divide { top.max(1.0) } else { 255.0 };
    for (c, plane) in out.chunks_exact_mut(n).enumerate() {
        plane.iter_mut().for_each(|v| *v = (*v / div - MEAN[c]) / STD[c]);
    }
    out
}

/// How sure the model is of a subject at least, and its least share of the photo (`AiSelect.standsOut` on the phone).
const SURE: f32 = 0.4;
const LEAST: f32 = 1.0 / 400.0;

/// U²-Net's answer, stretched to 0 to 1, as logits; nothing when nothing stands out.
fn subject(side: usize, p: &[f32]) -> Result<SegMask, String> {
    if p.len() < side * side {
        return Err("the subject's model answered too little".into());
    }
    let p = &p[..side * side];
    let (lo, hi) = p.iter().fold((f32::MAX, f32::MIN), |(lo, hi), v| (lo.min(*v), hi.max(*v)));
    // (stretched to its own range, faint guesses would look like a subject)
    if (p.iter().filter(|v| **v >= SURE).count() as f32) < p.len() as f32 * LEAST {
        return Ok(SegMask::from_logits(8, &[-15.0; 64]));
    }
    let span = (hi - lo).max(1e-6);
    let logits: Vec<f32> = p
        .iter()
        .map(|v| {
            let c = ((v - lo) / span).clamp(1e-4, 1.0 - 1e-4);
            (c / (1.0 - c)).ln()
        })
        .collect();
    Ok(SegMask::from_logits(side, &logits))
}

/// The sky's logit against all the other classes.
fn sky(side: usize, p: &[f32]) -> Result<SegMask, String> {
    let n = side * side;
    if p.len() < CLASSES * n {
        return Err("the sky's model answered too little".into());
    }
    let others = || p.chunks_exact(n).take(CLASSES).enumerate().filter(|(c, _)| *c != SKY).map(|(_, plane)| plane);
    // the strongest other class per pixel, then the sum against it (steady)
    let mut most = vec![f32::NEG_INFINITY; n];
    for plane in others() {
        most.iter_mut().zip(plane).for_each(|(m, v)| *m = m.max(*v));
    }
    let mut sums = vec![0.0f32; n];
    for plane in others() {
        for i in 0..n {
            // (what is too small to change the sum is also what a processor adds up slowest)
            let d = plane[i] - most[i];
            if d > -16.0 {
                sums[i] += d.exp();
            }
        }
    }
    let logits: Vec<f32> = (0..n).map(|i| p[SKY * n + i] - (most[i] + sums[i].ln())).collect();
    Ok(SegMask::from_logits(side, &logits))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_picture_is_stretched_and_normalized_as_on_the_phone() {
        // left half black, right half 100
        let rgba: Vec<u8> = (0..8).flat_map(|i| if i % 4 < 2 { [0, 0, 0, 255] } else { [100, 100, 100, 255] }).collect();
        let p = Picture { width: 4, height: 2, rgba: &rgba };
        let a = planes(&p, 4, true);
        assert_eq!(a.len(), 48);
        assert!((a[0] - (0.0 - 0.485) / 0.229).abs() < 1e-6 && (a[3] - (1.0 - 0.485) / 0.229).abs() < 1e-6, "divided by its brightest: 100");
        assert!((planes(&p, 4, false)[3] - (100.0 / 255.0 - 0.485) / 0.229).abs() < 1e-6);
    }

    #[test]
    fn answers_become_logits() {
        let l = subject(2, &[0.2, 0.4, 0.6, 1.0]).unwrap().logits().unwrap();
        assert!(l[0] < -9.0 && l[3] > 9.0 && (l[2] - 0.0).abs() < 0.2);
        let mut p = vec![0.0; CLASSES];
        p[SKY] = 8.0;
        let l = sky(1, &p).unwrap().logits().unwrap();
        assert!((l[0] - (8.0 - 149.0f32.ln())).abs() < 0.07, "{l:?}");
        assert!(!subject(2, &[0.0, 0.1, 0.02, 0.2]).unwrap().shows(), "an empty scene has no subject");
        assert!(subject(2, &[0.0]).is_err() && sky(1, &[0.0]).is_err());
    }

    /// With the real models (`LIGHTCRAFT_MODELS`: a folder with `u2netp.onnx` and `pp-mobileseg-base.onnx`).
    #[test]
    fn the_real_models_run() {
        let Some(dir) = std::env::var_os("LIGHTCRAFT_MODELS") else { return };
        // a bright disc on a dark ground, and a blue top half over a brown one
        let (w, h) = (512usize, 341usize);
        let mut disc = Vec::with_capacity(w * h * 4);
        for y in 0..h {
            for x in 0..w {
                let inside = (x as f32 - 256.0).hypot(y as f32 - 170.0) < 90.0;
                disc.extend(if inside { [230, 120, 60, 255] } else { [30, 40, 50, 255] });
            }
        }
        let m = find("subject", &Path::new(&dir).join("u2netp.onnx"), &Picture { width: w, height: h, rgba: &disc }).unwrap();
        let l = m.logits().unwrap();
        assert!(l[160 * 320 + 160] > 2.0 && l[10 * 320 + 10] < -2.0, "{} {}", l[160 * 320 + 160], l[10 * 320 + 10]);
        let m = find("sky", &Path::new(&dir).join("pp-mobileseg-base.onnx"), &Picture { width: w, height: h, rgba: &disc }).unwrap();
        assert_eq!(m.side, 512);
    }
}
