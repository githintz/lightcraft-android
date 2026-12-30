//! Removing the noise of RAW photos: the app runs the model, the engine does everything else
//! (`lightcraft_engine::denoise`).

use std::path::PathBuf;
use std::sync::{Arc, Mutex, PoisonError};

use lightcraft_engine::Session;
use lightcraft_engine::catalog::{MediaKind, Op, PhotoId};
use lightcraft_engine::denoise::{HostModelInfo, HostTile, PhotoState, host_model};
use serde_json::json;

use crate::{MobileError, MobileSession};

/// The Amount a photo starts with.
const START: f64 = 75.0;

/// Runs the model on one tile, as little-endian 32-bit floats.
#[uniffi::export(with_foreign)]
pub trait NoiseRunner: Send + Sync {
    fn run(&self, input: Vec<u8>) -> NoiseAnswer;
}

/// What the model made of a tile, or why it couldn't.
#[derive(Debug, Clone, uniffi::Record)]
pub struct NoiseAnswer {
    pub output: Vec<u8>,
    pub problem: Option<String>,
}

/// The model's file: `path` below the folder given to [`noise_setup`].
#[derive(Debug, Clone, uniffi::Record)]
pub struct NoiseModel {
    pub path: String,
    pub bytes: u64,
    pub sha256: String,
    /// Side of the square it is given (four planes of it), and of the one it gives back (three planes) is twice that.
    pub tile: u32,
}

/// How far removing the noise of a photo is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum NoiseStage {
    /// Not a RAW photo.
    NotRaw,
    /// It isn't turned on.
    Off,
    /// The model has to be downloaded first.
    NoModel,
    Waiting,
    Cleaning,
    Ready,
    /// A RAW that is no longer as the sensor saw it (a merged photo).
    NotThis,
    Failed,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct NoiseInfo {
    pub stage: NoiseStage,
    pub amount: f64,
    pub iso: Option<u32>,
    pub done: u32,
    pub total: u32,
    /// What the zoomed view shows is cleaned already, the rest isn't.
    pub shown: bool,
    /// Another number: the photo on the screen has to be drawn again.
    pub generation: u64,
    pub why: String,
}

/// What [`MobileSession::set_noise`] did: photos changed, and those that aren't RAWs.
#[derive(Debug, Clone, uniffi::Record)]
pub struct NoiseSet {
    pub changed: u32,
    pub others: u32,
    /// The step's mark, for its Undo (as `history_depth`).
    pub mark: u64,
}

/// The cleaned photos kept on the device.
#[derive(Debug, Clone, uniffi::Record)]
pub struct NoiseCache {
    pub photos: u32,
    pub bytes: u64,
}

#[derive(Clone)]
struct Host {
    dir: PathBuf,
    run: HostTile,
    show_parts: bool,
}

fn model() -> (lightcraft_engine::denoise::DenoiserManifest, HostModelInfo) {
    #[allow(unused_mut)]
    let mut m = host_model();
    // (the tests' stand-in for the 31 MB file: "a stand-in!!")
    #[cfg(test)]
    {
        m.1.bytes = 12;
        m.1.sha256 = "e1dbb139db71391a4ce35ff20be2705c43cbc134758f186e33ff6646a1fab166".into();
        (m.0.size_bytes, m.0.sha256) = (Some(m.1.bytes), Some(m.1.sha256.clone()));
    }
    m
}

static HOST: Mutex<Option<Host>> = Mutex::new(None);

/// The model's file, for the app to download and run.
#[uniffi::export]
pub fn noise_model() -> NoiseModel {
    let HostModelInfo { id, bytes, sha256, tile } = model().1;
    NoiseModel { path: format!("{id}/model.onnx"), bytes, sha256, tile }
}

/// Every session opened from now on removes noise with `runner`. The model's file is kept below `dir`. `show_parts`:
/// the device has the memory to show what is on the screen before the whole photo is done.
#[uniffi::export]
pub fn noise_setup(dir: String, runner: Arc<dyn NoiseRunner>, show_parts: bool) {
    let run: HostTile = Arc::new(move |input: &[f32]| {
        let bytes: Vec<u8> = input.iter().flat_map(|v| v.to_le_bytes()).collect();
        let answer = runner.run(bytes);
        match answer.problem {
            Some(why) => Err(why),
            None => Ok(answer.output.chunks_exact(4).map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]])).collect()),
        }
    });
    *HOST.lock().unwrap_or_else(PoisonError::into_inner) = Some(Host { dir: dir.into(), run, show_parts });
}

pub(crate) fn attach(s: &mut Session) {
    let host = HOST.lock().unwrap_or_else(PoisonError::into_inner).clone();
    if let Some(h) = host {
        s.set_denoise_host(h.dir, model().0, h.run, h.show_parts);
    }
}

/// A photo whose noise can be removed, as far as its record says.
fn is_raw(p: &lightcraft_engine::catalog::Photo) -> bool {
    p.kind == MediaKind::Raw
}

#[uniffi::export]
impl MobileSession {
    /// The model's file arrived or was deleted.
    pub fn noise_model_changed(&self) {
        self.lock().denoise_host_changed();
    }

    /// Remove the noise of photos `ids`: by `amount` (null: as much as it was, 75 the first time), or not at all
    /// (`on` false; the amount is remembered). One step. Photos that aren't RAWs stay as they are.
    pub fn set_noise(&self, ids: Vec<u64>, on: bool, amount: Option<f64>) -> Result<NoiseSet, MobileError> {
        let mut s = self.lock();
        let (mut ops, mut changed, mut others) = (Vec::new(), 0, 0);
        let pin = s.denoise_host_pin();
        for id in ids.into_iter().map(PhotoId) {
            let Some(p) = s.catalog.photo(id) else { continue };
            if !is_raw(p) {
                others += 1;
                continue;
            }
            let Some(now) = s.develop_of(id) else { continue };
            let mut d = (*now).clone();
            let e = &mut d.enhance;
            if on {
                e.denoise = match amount.filter(|a| a.is_finite()) {
                    Some(a) => a.clamp(0.0, 100.0),
                    None if e.denoise > 0.0 && e.denoise.is_finite() => e.denoise,
                    None => START,
                };
                e.denoise_model = pin.clone();
            }
            e.denoise_on = Some(on);
            if d.enhance == now.enhance {
                continue;
            }
            if let Some(op) = s.develop_op(id, d, "Remove noise") {
                ops.push(op);
                changed += 1;
            }
        }
        if !ops.is_empty() {
            let op = if ops.len() == 1 { ops.remove(0) } else { Op::Batch { ops } };
            s.commit("Remove noise", op).map_err(|e| MobileError::Command(e.to_string()))?;
        }
        Ok(NoiseSet { changed, others, mark: (s.undo_dropped + s.undo.len()) as u64 })
    }

    /// Of `ids`, how many are RAW photos.
    pub fn count_raws(&self, ids: Vec<u64>) -> u32 {
        let s = self.lock();
        ids.into_iter().filter(|id| s.catalog.photo(PhotoId(*id)).is_some_and(|p| is_raw(p))).count() as u32
    }

    /// Asked for a few times a second while photo `id` is open: starts and carries on removing its noise. `retry`:
    /// also when it failed before; `work` false: only how it stands (its original isn't here yet). Any other
    /// photo's work is stopped.
    pub fn noise_pump(&self, id: u64, retry: bool, work: bool) -> Result<NoiseInfo, MobileError> {
        let mut s = self.lock();
        let photo = PhotoId(id);
        let running = s.execute("denoise.status", &json!({}))?["running"]["photo"].as_u64();
        let develop = s.develop_of(photo).ok_or(MobileError::NoPhoto(id))?;
        let wanted = develop.denoise_amount() > 0.0;
        if running.is_some_and(|r| r != id) || !wanted {
            s.execute("denoise.cancel", &json!({"all": true}))?;
        }
        let ready = s.denoise_host_ready();
        if wanted && ready && work {
            s.execute("denoise.queue", &json!({"ids": [id], "retry": retry}))?;
        }
        s.execute("denoise.pump", &json!({"pace": "full"}))?;
        let p = s.catalog.photo(photo).ok_or(MobileError::NoPhoto(id))?;
        let mut info = NoiseInfo {
            stage: NoiseStage::Waiting,
            amount: develop.enhance.denoise,
            iso: p.meta.iso,
            done: 0,
            total: 0,
            shown: s.denoise_part_shown(photo),
            generation: s.denoise_generation(),
            why: String::new(),
        };
        let on = develop.enhance.denoise_enabled();
        info.stage = if !is_raw(p) {
            NoiseStage::NotRaw
        } else if !on {
            NoiseStage::Off
        } else if !ready {
            NoiseStage::NoModel
        } else {
            match s.denoise_photo_state(photo) {
                PhotoState::Ready => NoiseStage::Ready,
                PhotoState::Running { done, total } => {
                    (info.done, info.total) = (done as u32, total as u32);
                    NoiseStage::Cleaning
                }
                PhotoState::Failed { why, unsupported } => {
                    info.why = why;
                    if unsupported { NoiseStage::NotThis } else { NoiseStage::Failed }
                }
                PhotoState::NotApplicable => NoiseStage::NotThis,
                // (an amount of 0: there is nothing to do)
                PhotoState::Idle if !wanted => NoiseStage::Ready,
                PhotoState::Idle | PhotoState::Queued { .. } => NoiseStage::Waiting,
            }
        };
        Ok(info)
    }

    /// No photo is open any more: what is being cleaned for the screen is let go.
    pub fn noise_stop(&self) {
        let _ = self.run("denoise.cancel", json!({"all": true}));
        let _ = self.run("denoise.pump", json!({"pace": "pause"}));
    }

    /// At most `gigabytes` of cleaned photos are kept on the device.
    pub fn noise_limit(&self, gigabytes: u32) -> Result<(), MobileError> {
        self.run("denoise.settings", json!({"auto": false, "cacheGb": gigabytes.max(1)})).map(|_| ())
    }

    /// The cleaned photos kept on the device.
    pub fn noise_cache(&self) -> Result<NoiseCache, MobileError> {
        let c = self.run("denoise.status", json!({}))?["cache"].take();
        Ok(NoiseCache { photos: c["files"].as_u64().unwrap_or(0) as u32, bytes: c["bytes"].as_u64().unwrap_or(0) })
    }

    /// Delete them: each is cleaned again when it is opened or saved.
    pub fn noise_clear(&self) -> Result<(), MobileError> {
        self.run("denoise.clear", json!({})).map(|_| ())
    }
}
