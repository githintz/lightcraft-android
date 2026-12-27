//! Parts of a person (face skin, hair, clothes…) for a preset's masks, found with the same models and
//! rules as on the phone: the engine says at what each model looks ([`lightcraft_android::PartsFinder`]),
//! this runs them (tract). RTMDet (OpenMMLab), RTMPose (OpenMMLab) and MediaPipe's face and selfie
//! models are Apache-2.0.

use std::path::PathBuf;
use std::sync::Arc;

use lightcraft_android::{PartsFinder, PartsModel, SeenOutline, SeenView, parts_begin};
use tract_onnx::prelude::*;

use crate::select::Picture;

/// Where each model is.
pub struct Models {
    /// Who is on a photo (RTMDet-Ins tiny).
    pub people: PathBuf,
    pub pose: PathBuf,
    pub face: PathBuf,
    pub points: PathBuf,
    pub regions: PathBuf,
}

impl Models {
    /// From a job's `models`; `None` when one is missing.
    pub fn of(models: &serde_json::Value) -> Option<Models> {
        let at = |k: &str| models[k].as_str().map(PathBuf::from);
        Some(Models { people: at("people")?, pose: at("pose")?, face: at("face")?, points: at("points")?, regions: at("regions")? })
    }
}

/// Its side, and what it leaves around the photo.
const SIDE: usize = 640;
const GREY: f32 = 114.0;
/// (blue, green, red)
const MEAN: [f32; 3] = [103.53, 116.28, 123.675];
const STD: [f32; 3] = [57.375, 57.12, 58.395];
/// Less sure than this, the model is guessing.
const LEAST: f32 = 0.25;

type Runnable = Arc<TypedRunnableModel>;

/// How many things the people finder outlines at most.
const MOST: usize = 40;

/// The people finder's file as this runtime can use it. It gives three numbers as such where lists of
/// one are wanted, and it outlines as many things as it found, up to 100, where the number has to be
/// known before: here it is always [`MOST`], filled up with things it is not sure of at all, of which the
/// file itself adds one. (The names are this file's; it is checked before it gets here.)
fn fixed(g: &mut tract_onnx::pb::GraphProto) {
    let of_nms: Vec<String> = g.node.iter().filter(|n| n.op_type == "NonMaxSuppression").flat_map(|n| n.input.iter().skip(2).cloned()).collect();
    if of_nms.is_empty() {
        return;
    }
    if let Some(n) = g.node.iter_mut().find(|n| n.name == "/Reshape_17") {
        n.input[0] = "onnx::Where_1161".into();
    }
    let constants = g.node.iter_mut().filter(|n| n.op_type == "Constant").flat_map(|n| {
        let name = n.output.first().cloned().unwrap_or_default();
        n.attribute.iter_mut().filter_map(|a| a.t.as_mut()).map(move |t| (name.clone(), t))
    });
    for (name, t) in constants.chain(g.initializer.iter_mut().map(|t| (t.name.clone(), t))) {
        if of_nms.contains(&name) && t.dims.is_empty() {
            t.dims = vec![1];
        }
        match name.as_str() {
            "onnx::Where_1161" => t.raw_data = (MOST as i64).to_le_bytes().to_vec(),
            // nothing where it is not sure: rows, labels, and which of the places it was
            "/Constant_37_output_0" | "/Constant_38_output_0" | "/Constant_43_output_0" => {
                let along = if t.dims.len() > 1 { 1 } else { 0 };
                t.dims[along] = MOST as i64;
                t.raw_data = t.raw_data.repeat(MOST);
            }
            _ => {}
        }
    }
}

fn load(path: &std::path::Path, shape: &[usize]) -> TractResult<Runnable> {
    let onnx = tract_onnx::onnx();
    let mut proto = onnx.proto_model_for_path(path)?;
    if let Some(g) = proto.graph.as_mut() {
        fixed(g);
    }
    let mut m = onnx.model_for_proto_model(&proto)?;
    m.set_input_fact(0, f32::fact(shape).into())?;
    m.into_optimized()?.into_runnable()
}

fn run(m: &Runnable, shape: &[usize], input: &[f32]) -> TractResult<Vec<Tensor>> {
    let out = m.run(tvec!(Tensor::from_shape(shape, input)?.into()))?;
    out.iter().map(|t| t.cast_to::<f32>().map(|t| t.into_owned())).collect()
}

fn floats(t: &Tensor) -> TractResult<Vec<f32>> {
    Ok(t.to_plain_array_view::<f32>()?.iter().copied().collect())
}

/// Who is on `p`, outlined as the phone's `AiPeople` does it.
fn people(model: &std::path::Path, p: &Picture) -> TractResult<SeenView> {
    let k = SIDE as f32 / p.width.max(p.height) as f32;
    let fit = |n: usize| ((n as f32 * k).round() as usize).clamp(1, SIDE);
    let (rw, rh) = (fit(p.width), fit(p.height));
    let n = SIDE * SIDE;
    let mut input: Vec<f32> = (0..3 * n).map(|i| (GREY - MEAN[i / n]) / STD[i / n]).collect();
    let near = |i: usize, of: usize, to: usize| {
        let s = ((i as f32 + 0.5) * of as f32 / to as f32 - 0.5).clamp(0.0, (of - 1) as f32);
        (s as usize, (s as usize + 1).min(of - 1), s.fract())
    };
    for y in 0..rh {
        let (y0, y1, ty) = near(y, p.height, rh);
        for x in 0..rw {
            let (x0, x1, tx) = near(x, p.width, rw);
            for c in 0..3 {
                let at = |x: usize, y: usize| f32::from(p.rgba[(y * p.width + x) * 4 + 2 - c]);
                let (top, low) = (at(x0, y0) * (1.0 - tx) + at(x1, y0) * tx, at(x0, y1) * (1.0 - tx) + at(x1, y1) * tx);
                input[c * n + y * SIDE + x] = (top * (1.0 - ty) + low * ty - MEAN[c]) / STD[c];
            }
        }
    }
    let shape = [1, 3, SIDE, SIDE];
    let out = run(&load(model, &shape)?, &shape, &input)?;
    let (boxes, labels) = (floats(&out[0])?, floats(&out[1])?);
    let masks = floats(&out[2])?;
    let outlines = boxes.as_chunks::<5>().0.iter().zip(&labels).enumerate().filter_map(|(i, (b, label))| {
        // (only people are asked for)
        if b[4] < LEAST || *label != 0.0 {
            return None;
        }
        let (x0, y0) = ((b[0].max(0.0) as usize).saturating_sub(2), (b[1].max(0.0) as usize).saturating_sub(2));
        let (x1, y1) = ((b[2].ceil().max(0.0) as usize + 2).min(rw), (b[3].ceil().max(0.0) as usize + 2).min(rh));
        if x1 < x0 + 2 || y1 < y0 + 2 {
            return None;
        }
        let (w, h) = (x1 - x0, y1 - y0);
        let data = (0..w * h).map(|j| (masks[i * n + (y0 + j / w) * SIDE + x0 + j % w] * 255.0) as u8).collect();
        let (u, v) = (|x: usize| f64::from(x as f32 / k / p.width as f32).min(1.0), |y: usize| f64::from(y as f32 / k / p.height as f32).min(1.0));
        Some(SeenOutline { label: 0, score: b[4], rect: vec![u(x0), v(y0), u(x1), v(y1)], width: w as u32, height: h as u32, data })
    });
    Ok(SeenView { rect: vec![0.0, 0.0, 1.0, 1.0], outlines: outlines.collect() })
}

/// The parts of everybody on `p`.
pub fn find(models: &Models, p: &Picture) -> Result<Arc<PartsFinder>, String> {
    let fail = |e: TractError| format!("a model for parts of a person doesn't run: {e:#}");
    let seen = people(&models.people, p).map_err(fail)?;
    let finder = parts_begin(p.rgba.to_vec(), p.width as u32, p.height as u32, vec![seen]).map_err(|e| e.to_string())?;
    let mut ready: Vec<(PartsModel, Runnable)> = Vec::new();
    while let Some(s) = finder.next() {
        let shape: Vec<usize> = s.shape.iter().map(|n| usize::try_from(*n).unwrap_or(1)).collect();
        let m = match ready.iter().find(|(m, _)| *m == s.model) {
            Some((_, m)) => m.clone(),
            None => {
                let path = match s.model {
                    PartsModel::Pose => &models.pose,
                    PartsModel::Face => &models.face,
                    PartsModel::Points => &models.points,
                    PartsModel::Regions => &models.regions,
                };
                let m = load(path, &shape).map_err(fail)?;
                ready.push((s.model, m.clone()));
                m
            }
        };
        let input: Vec<f32> = s.input.as_chunks::<4>().0.iter().map(|b| f32::from_le_bytes(*b)).collect();
        let out = run(&m, &shape, &input).and_then(|o| o.iter().map(floats).collect::<TractResult<Vec<_>>>()).map_err(fail)?;
        finder.answer(out.iter().map(|o| o.iter().flat_map(|v| v.to_le_bytes()).collect()).collect()).map_err(|e| e.to_string())?;
    }
    Ok(finder)
}
