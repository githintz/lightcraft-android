//! A denoise model the app runs itself (the phone's: ONNX Runtime), and showing the part of the photo that is on the
//! screen before the whole of it is done.
//!
//! The app hands over one function that runs a tile ([`HostTile`]). Such a model uses every core for one tile, so a
//! picture is made by [`lightcraft_denoise::lean`], in half the memory, starting with what the zoomed view shows
//! ([`Session::denoise_look`]). When those tiles are done they are developed as the photo's own source was and laid
//! over it ([`ShownPart`]) in the zoomed view only: nothing that is kept ever holds a photo that is cleaned in part.

use super::model::{Loader, Model, RunOn};
use super::products::{JobSpec, MakeError, Progress};
use super::{Arc, DenoiseModelPin, DenoiserManifest, PathBuf, PhotoId, PoisonError, RunError, Session, TileRunner, Value, json};
use crate::files::TwinColour;
use crate::media::ShownPart;
use lightcraft_denoise::lean::{Area, HalfRgb, Looking, denoise_bayer_lean};

/// Runs the model on one tile: four planes `[R, G1, G2, B]` in, camera RGB planes of twice the side out.
pub type HostTile = Arc<dyn Fn(&[f32]) -> Result<Vec<f32>, String> + Send + Sync>;

/// The model the phone downloads and runs, in short.
#[derive(Clone, Debug)]
pub struct HostModelInfo {
    pub id: String,
    pub bytes: u64,
    pub sha256: String,
    pub tile: u32,
}

/// LightCraft's own Bayer model (`tools/denoise-train` in the desktop's repository), as the phone uses it.
pub fn host_model() -> (DenoiserManifest, HostModelInfo) {
    use lightcraft_denoise::licence::{Commercial, Licence};
    use lightcraft_denoise::manifest::{Domain, Gain};
    let info = HostModelInfo {
        id: "lightcraft-bayer".into(),
        bytes: 31_091_398,
        sha256: "abd3c4cdea163b27439cefae8972a21755510bce18ee036e991d20cf3247dea9".into(),
        tile: 512,
    };
    let manifest = DenoiserManifest {
        id: info.id.clone(),
        name: "LightCraft Denoise (Bayer)".into(),
        version: "0.1.0".into(),
        licence: Licence {
            name: "MIT OR Apache-2.0".into(),
            commercial: Commercial::Yes,
            url: Some("https://github.com/storytold/lightcraft/blob/main/LICENSE-MIT".into()),
            notice: String::new(),
        },
        source: Some("https://github.com/storytold/lightcraft/tree/main/tools/denoise-train".into()),
        sha256: Some(info.sha256.clone()),
        size_bytes: Some(info.bytes),
        provenance: "Trained by the LightCraft project on photos in the public domain (CC0).".into(),
        domain: Domain::BayerToRgb,
        tile: info.tile,
        overlap: 64,
        gain: Gain::None,
    };
    (manifest, info)
}

/// How the source a zoomed view shows was decoded, to develop the cleaned picture the same way.
#[derive(Clone)]
pub(crate) struct ShowDecode {
    pub camera_profile: Option<Arc<lightcraft_raw::dcp::DcpProfile>>,
    pub infrared: bool,
    pub lens: Option<lightcraft_develop::EmbeddedLens>,
}

struct HostModel {
    run: HostTile,
    tile: usize,
}

impl TileRunner for HostModel {
    fn run(&self, input: &[f32]) -> Result<Vec<f32>, RunError> {
        (self.run)(input).map_err(RunError::Runtime)
    }
}

impl Model for HostModel {
    fn runner(&self, _: RunOn, _: usize) -> (&dyn TileRunner, usize) {
        (self, 1)
    }

    /// A grey ramp comes back as about the same grey ramp.
    fn self_test(&self, _: RunOn) -> Result<Value, String> {
        let t = self.tile;
        let input: Vec<f32> = (0..4 * t * t).map(|i| 0.1 + 0.2 * (i % t) as f32 / t as f32).collect();
        let out = (self.run)(&input)?;
        if out.len() != 12 * t * t || out.iter().any(|v| !v.is_finite()) {
            return Err("the model's answer is not a picture".into());
        }
        let mean = |v: &[f32]| v.iter().map(|&x| f64::from(x)).sum::<f64>() / v.len().max(1) as f64;
        let (before, after) = (mean(&input), mean(&out));
        if (after / before - 1.0).abs() > 0.25 {
            return Err(format!("the model changes the brightness ({before:.3} became {after:.3})"));
        }
        Ok(json!({"ok": true, "device": "host"}))
    }

    fn bytes_per_tile(&self) -> usize {
        400 << 20
    }

    fn lean(&self) -> bool {
        true
    }
}

fn host_loader(run: HostTile) -> Loader {
    Arc::new(move |_, manifest| Ok(Arc::new(HostModel { run: run.clone(), tile: manifest.tile as usize }) as Arc<dyn Model>))
}

impl Session {
    /// The app runs `model` itself and keeps its file as `<dir>/<id>/model.onnx` (it may come later:
    /// [`Self::denoise_host_changed`]). No other model is used here, the engine's own neither: a photo that asks for
    /// noise removal says that the model is missing. `show_parts`: there is memory for showing what is on the screen
    /// before the whole photo is done.
    pub fn set_denoise_host(&mut self, dir: PathBuf, model: DenoiserManifest, run: HostTile, show_parts: bool) {
        self.denoise.loader = host_loader(run);
        self.denoise.show_parts = show_parts;
        self.denoise.host = Some(model);
        self.set_denoise_models_dir(Some(dir));
        self.denoise_host_changed();
    }

    /// The model's file arrived or was deleted.
    pub fn denoise_host_changed(&mut self) {
        let (Some(m), Some(dir)) = (&self.denoise.host, &self.denoise.models_dir) else { return };
        let dir = dir.join(&m.id);
        let there = std::fs::metadata(dir.join("model.onnx")).is_ok_and(|f| m.size_bytes.is_none_or(|n| n == f.len()));
        let manifest = dir.join("denoise-model.json");
        let written = if there {
            serde_json::to_vec_pretty(m).map_err(|e| e.to_string()).and_then(|b| super::settings::write_atomic(&manifest, &b))
        } else {
            let _ = std::fs::remove_file(&manifest);
            Ok(())
        };
        if let Err(why) = written {
            log::warn!("the noise model: {why}");
        }
        self.denoise_forget_loaded_models();
        self.denoise.touch();
        self.denoise_refresh_active(true);
    }

    /// The app's model is here.
    pub fn denoise_host_ready(&self) -> bool {
        self.denoise.host.as_ref().is_some_and(|m| self.denoise.active.as_ref().is_some_and(|a| a.id == m.id))
    }

    /// The model photos are given here ([`Self::set_denoise_host`]).
    pub fn denoise_host_pin(&self) -> Option<DenoiseModelPin> {
        // (a model that comes without its fingerprint has the one of its file)
        if self.denoise_host_ready()
            && let Some(active) = &self.denoise.active
        {
            return Some(active.pin());
        }
        self.denoise.host.as_ref().map(|m| DenoiseModelPin { id: m.id.clone(), version: m.version.clone(), sha256: m.sha256.clone() })
    }

    /// What the zoomed view shows of photo `id` is on the screen cleaned, the rest isn't done yet.
    pub fn denoise_part_shown(&self, id: PhotoId) -> bool {
        self.denoise.running.as_ref().is_some_and(|r| r.photo == id && r.progress.part.lock().unwrap_or_else(PoisonError::into_inner).is_some())
    }

    /// Changes whenever a photo on the screen has to be drawn again.
    pub fn denoise_generation(&self) -> u64 {
        self.denoise.generation
    }

    /// The zoomed view of photo `id` shows `at` (0..1 of the photo as it is stored, turned upright): clean that first.
    /// What is ready of it, for the view.
    pub(crate) fn denoise_look(&mut self, id: PhotoId, at: [f64; 4]) -> Option<Arc<ShownPart>> {
        if !self.denoise.show_parts {
            return None;
        }
        self.denoise.looking = Some((id, at));
        let r = self.denoise.running.as_ref().filter(|r| r.photo == id && !r.superseded)?;
        *r.progress.at.lock().unwrap_or_else(PoisonError::into_inner) = Some(at);
        r.progress.part.lock().unwrap_or_else(PoisonError::into_inner).clone().filter(|p| p.product_key == r.key)
    }

    /// A photo's full-size source arrived while its cleaned part waited for it: the view is drawn again.
    pub(crate) fn denoise_full_source_arrived(&mut self, id: PhotoId) {
        let waits = self
            .denoise
            .running
            .as_ref()
            .is_some_and(|r| r.photo == id && r.progress.part.lock().unwrap_or_else(PoisonError::into_inner).is_some());
        if waits {
            self.denoise.generation += 1;
        }
    }
}

/// A mosaic ready for the model, and the file it came from when a part may be shown.
pub(super) struct Lean<'a> {
    pub mosaic: &'a [f32],
    pub size: (usize, usize),
    pub layout: super::Layout,
    /// How the photo lies on the mosaic (its crop) and is turned, and its file: `None` when no part can be shown.
    pub shown: Option<(Vec<u8>, lightcraft_geom::Orientation, Area)>,
}

/// Run `runner` over a photo's mosaic, showing the part somebody is looking at on the way. The cleaned picture, and how
/// to develop it when a view is waiting for it.
pub(super) fn run_lean(
    spec: &JobSpec,
    progress: Option<&Progress>,
    lean: Lean<'_>,
    runner: &dyn TileRunner,
    params: &super::Params,
    ctl: &super::Control<'_>,
) -> Result<(HalfRgb, Option<TwinColour>), MakeError> {
    let (Some(progress), Some(show), Some((bytes, orientation, crop))) = (progress, &spec.show, lean.shown) else {
        return Ok((denoise_bayer_lean(lean.mosaic, lean.size, lean.layout, runner, params, ctl, None)?, None));
    };
    std::thread::scope(|scope| {
        // how the photo's own source was developed takes about as long as a few tiles: worked out beside them
        let working = std::thread::Builder::new().name("denoise-colour".into()).stack_size(super::model::STACK).spawn_scoped(scope, move || {
            crate::files::twin_colour(
                bytes,
                crate::media::RawDecode { dcp: show.camera_profile.as_deref(), outliers: false, infrared: show.infrared, lens: show.lens.as_ref() },
            )
        });
        let mut working = working.ok();
        let mut colour: Option<TwinColour> = None;
        let at = || progress.at.lock().unwrap_or_else(PoisonError::into_inner).map(|at| on_sensor(at, orientation, crop));
        let mut done = |picture: &HalfRgb, area: Area| {
            if let Some(w) = working.take() {
                colour = w.join().ok().flatten();
            }
            let part = colour.as_ref().and_then(|c| c.part(picture, area, &spec.key));
            if let Some(part) = part {
                *progress.part.lock().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(part));
                progress.shown.fetch_add(1, super::Ordering::Relaxed);
            }
        };
        let picture = denoise_bayer_lean(lean.mosaic, lean.size, lean.layout, runner, params, ctl, Some(Looking { at: &at, done: &mut done }))?;
        if let Some(w) = working.take() {
            colour = w.join().ok().flatten();
        }
        let watched = progress.at.lock().unwrap_or_else(PoisonError::into_inner).is_some();
        Ok((picture, colour.filter(|_| watched)))
    })
}

/// Where `at` (0..1 of the photo turned upright) lies on the sensor's active area, whose `crop` is the photo.
fn on_sensor(at: [f64; 4], orientation: lightcraft_geom::Orientation, crop: Area) -> Area {
    let r = orientation.inverse().map_norm_rect(lightcraft_geom::Rect { x0: at[0], y0: at[1], x1: at[2], y1: at[3] });
    let (w, h) = (crop.x1 - crop.x0, crop.y1 - crop.y0);
    let px = |v: f64, n: usize, up: bool| {
        let v = v.clamp(0.0, 1.0) * n as f64;
        (if up { v.ceil() } else { v.floor() }) as usize
    };
    Area {
        x0: crop.x0 + px(r.x0, w, false),
        y0: crop.y0 + px(r.y0, h, false),
        x1: crop.x0 + px(r.x1, w, true),
        y1: crop.y0 + px(r.y1, h, true),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lightcraft_geom::Orientation;

    #[test]
    fn what_the_screen_shows_is_found_on_the_sensor_however_the_camera_was_held() {
        let crop = Area { x0: 10, y0: 20, x1: 610, y1: 420 };
        // the top left corner of the upright photo
        let at = [0.0, 0.0, 0.1, 0.2];
        assert_eq!(on_sensor(at, Orientation::Normal, crop), Area { x0: 10, y0: 20, x1: 70, y1: 100 });
        // turned clockwise by the viewer: that corner is the sensor's bottom left
        assert_eq!(on_sensor(at, Orientation::Rotate90, crop), Area { x0: 10, y0: 20 + 360, x1: 10 + 120, y1: 420 });
        assert_eq!(on_sensor(at, Orientation::Rotate180, crop), Area { x0: 610 - 60, y0: 420 - 80, x1: 610, y1: 420 });
    }
}
