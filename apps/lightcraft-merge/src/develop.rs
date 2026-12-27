//! One photo developed with the look of a preset, as the phone does it for a client album.
//!
//! ```json
//! {"command": "develop", "file": "/a.NEF", "look": {"light": {"contrast": 20}}, "amount": 100,
//!  "quality": 92, "longEdge": 2048, "models": {"subject": "/u2netp.onnx"},
//!  "work": "/tmp/job", "jpeg": "/tmp/job/a.jpg"}
//! ```
//!
//! `look` is the preset's settings, `amount` its strength in percent; without `longEdge` the JPEG is
//! as large as the photo. `kind` "hdr" makes a JPEG that also holds the bright parts above white, for
//! screens that can show them, and "tiff" a 16-bit TIFF; `auto` puts the look on top of LightCraft's
//! Auto Settings (for a merged HDR photo), and `removeLocation` leaves out where it was taken. `jpeg`
//! is where the result goes, whichever it is. When the look has masks for the photo's subject, its background or the
//! sky, `models` says where the model is that finds it ([`crate::select`]); without it the job is
//! refused, rather than developed with a guess. Parts of a person ("face skin") need five: `people`, `pose`,
//! `face`, `points` and `regions` ([`crate::parts`]); a mask of something that isn't on the photo is left out. `{"command": "develop.selects", "look": …}` answers
//! which are needed: `{"selects": ["subject"]}`.

use std::path::Path;

use serde_json::{Value, json};

use crate::parts::{self, Models};
use crate::select::{self, INPUT_EDGE, Picture};
use crate::{import, session, text};

fn look(job: &Value) -> Result<&Value, String> {
    let l = &job["look"];
    if l.is_object() { Ok(l) } else { Err("the job has no `look`".into()) }
}

/// What the look's masks need found on each photo.
pub fn selects(job: &Value) -> Result<Value, String> {
    let (session, library) = session(job)?;
    let kinds = session.look_selections(look(job)?.to_string());
    drop(session);
    let _ = std::fs::remove_dir_all(&library);
    Ok(json!({ "selects": kinds }))
}

/// The export options of the file asked for.
fn kind(job: &Value) -> Result<Value, String> {
    match job["kind"].as_str() {
        None | Some("jpeg") => Ok(json!({"format": "jpeg"})),
        Some("hdr") => Ok(json!({"format": "jpeg", "hdr": true})),
        Some("tiff") => Ok(json!({"format": "tiff", "tiffCompression": "zip"})),
        Some(other) => Err(format!("`{other}` is no kind of file this program makes")),
    }
}

pub fn develop(job: &Value) -> Result<Value, String> {
    let look = look(job)?.to_string();
    let jpeg = text(job, "jpeg")?;
    let (session, library) = session(job)?;
    let id = import(&session, text(job, "file")?)?;
    let kinds = session.look_selections(look.clone());
    if !kinds.is_empty() {
        let r = session.render_segment_input(id, INPUT_EDGE).map_err(|e| e.to_string())?;
        let picture = Picture { width: r.width as usize, height: r.height as usize, rgba: &r.rgba };
        let (people, kinds): (Vec<&String>, Vec<&String>) = kinds.iter().partition(|k| lightcraft_android::parts_has((*k).clone()));
        if !people.is_empty() {
            let models = Models::of(&job["models"]).ok_or("the look needs the models for parts of a person")?;
            let r = session.render_segment_input(id, lightcraft_android::parts_edge()).map_err(|e| e.to_string())?;
            let finder = parts::find(&models, &Picture { width: r.width as usize, height: r.height as usize, rgba: &r.rgba })?;
            session.set_parts(id, &finder, people.into_iter().cloned().collect());
        }
        for kind in kinds {
            let model = job["models"][kind].as_str().ok_or_else(|| format!("the look needs the model for `{kind}`"))?;
            let seg = select::find(kind, Path::new(model), &picture)?;
            let seg = serde_json::to_string(&seg).map_err(|e| e.to_string())?;
            session.set_selection(id, kind.clone(), seg).map_err(|e| e.to_string())?;
        }
    }
    let mut options = json!({"quality": job["quality"].as_u64().unwrap_or(92).clamp(1, 100)});
    for (k, v) in kind(job)?.as_object().into_iter().flatten() {
        options[k] = v.clone();
    }
    for k in ["auto", "removeLocation"] {
        if job[k] == json!(true) {
            options[k] = json!(true);
        }
    }
    if let Some(edge) = job["longEdge"].as_u64() {
        options["longEdge"] = json!(edge);
    }
    let out = session.export_look(id, options.to_string(), look, job["amount"].as_f64().unwrap_or(100.0)).map_err(|e| e.to_string())?;
    std::fs::write(jpeg, &out.bytes).map_err(|e| format!("can't write {jpeg}: {e}"))?;
    drop(session);
    // (left behind it would only take space)
    let _ = std::fs::remove_dir_all(&library);
    Ok(json!({"width": out.width, "height": out.height, "selects": kinds}))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A folder of its own for a test, taken away afterwards.
    struct Dir(std::path::PathBuf);

    impl Dir {
        fn new(name: &str) -> Dir {
            let d = std::env::temp_dir().join(format!("lightcraft-merge-{name}-{}", std::process::id()));
            let _ = std::fs::remove_dir_all(&d);
            std::fs::create_dir_all(&d).unwrap();
            Dir(d)
        }
        fn path(&self, name: &str) -> String {
            self.0.join(name).to_string_lossy().into_owned()
        }
    }

    impl Drop for Dir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    /// A small grey BMP: the simplest picture there is.
    fn photo(path: &str) {
        let (w, h) = (60u32, 40u32);
        let mut b = b"BM".to_vec();
        for v in [54 + w * h * 3, 0, 54, 40, w, h] {
            b.extend(v.to_le_bytes());
        }
        b.extend([1, 0, 24, 0]);
        b.extend([0; 24]);
        b.extend((0..w * h).flat_map(|i| [(80 + i % 60) as u8; 3]));
        std::fs::write(path, b).unwrap();
    }

    #[test]
    fn a_photo_is_developed_with_a_look_in_its_size() {
        let d = Dir::new("look");
        photo(&d.path("a.bmp"));
        let job = |exposure: f64, edge: Option<u32>, out: &str| {
            json!({"command": "develop", "file": d.path("a.bmp"), "look": {"light": {"exposure": exposure}}, "longEdge": edge,
                "work": d.path("work"), "jpeg": d.path(out)})
        };
        assert_eq!(develop(&job(0.0, None, "plain.jpg")).unwrap(), json!({"width": 60, "height": 40, "selects": []}));
        assert_eq!(develop(&job(2.0, Some(30), "small.jpg")).unwrap()["width"], 30);
        develop(&job(2.0, None, "bright.jpg")).unwrap();
        let read = |n: &str| std::fs::read(d.path(n)).unwrap();
        assert!(read("plain.jpg").starts_with(&[0xff, 0xd8]) && read("plain.jpg") != read("bright.jpg"));
        assert!(!d.0.join("work/library").exists(), "nothing of the photo is left");
    }

    #[test]
    fn a_look_whose_subject_cant_be_found_is_refused() {
        let d = Dir::new("masks");
        photo(&d.path("a.bmp"));
        let look = json!({"masks": [{"id": 1, "name": "Behind", "components": [{"shape": {"kind": "background"}}], "adjust": {"exposure": -1.0}}]});
        assert_eq!(selects(&json!({"look": look, "work": d.path("work")})).unwrap(), json!({"selects": ["subject"]}));
        let job = json!({"command": "develop", "file": d.path("a.bmp"), "look": look, "work": d.path("work"), "jpeg": d.path("a.jpg")});
        assert!(develop(&job).unwrap_err().contains("model for `subject`"));
        assert!(!d.0.join("a.jpg").exists());
    }

    #[test]
    fn a_look_for_a_face_needs_its_models() {
        let d = Dir::new("parts");
        photo(&d.path("a.bmp"));
        let look = json!({"light": {"exposure": 1.0}, "masks": [{"id": 1, "name": "Face", "components": [{"shape": {"kind": "prompt", "text": "face skin"}}], "adjust": {"exposure": 1.0}}]});
        let mut job = json!({"command": "develop", "file": d.path("a.bmp"), "look": look, "work": d.path("work"), "jpeg": d.path("a.jpg")});
        assert_eq!(selects(&job).unwrap(), json!({"selects": ["face skin"]}));
        assert!(develop(&job).unwrap_err().contains("parts of a person"));
        // with them (`LIGHTCRAFT_MODELS`): there is nobody on it, so only the rest of the look is there
        let Some(dir) = std::env::var_os("LIGHTCRAFT_MODELS").map(std::path::PathBuf::from).filter(|d| d.join("rtmpose-s.onnx").exists()) else { return };
        for (name, file) in [("people", "rtmdet-ins-tiny.onnx"), ("pose", "rtmpose-s.onnx"), ("face", "face-find.onnx"), ("points", "face-points.onnx"), ("regions", "selfie-multiclass.onnx")] {
            job["models"][name] = json!(dir.join(file));
        }
        develop(&job).unwrap();
        let with = std::fs::read(d.path("a.jpg")).unwrap();
        job["look"] = json!({"light": {"exposure": 1.0}});
        develop(&job).unwrap();
        assert_eq!(with, std::fs::read(d.path("a.jpg")).unwrap());
    }

    #[test]
    fn each_kind_of_file_is_what_it_says() {
        let d = Dir::new("kinds");
        photo(&d.path("a.bmp"));
        let make = |more: Value, out: &str| {
            let mut job = json!({"command": "develop", "file": d.path("a.bmp"), "look": {}, "work": d.path("work"), "jpeg": d.path(out)});
            for (k, v) in more.as_object().unwrap() {
                job[k] = v.clone();
            }
            develop(&job).map(|_| std::fs::read(d.path(out)).unwrap())
        };
        let has = |b: &[u8], what: &str| b.windows(what.len()).any(|w| w == what.as_bytes());
        let plain = make(json!({}), "plain.jpg").unwrap();
        let hdr = make(json!({"kind": "hdr", "auto": true, "removeLocation": true}), "hdr.jpg").unwrap();
        assert!(hdr.starts_with(&[0xff, 0xd8]) && has(&hdr, "hdrgm:") && !has(&plain, "hdrgm:"));
        let tiff = make(json!({"kind": "tiff", "longEdge": 30}), "a.tif").unwrap();
        assert!(tiff.starts_with(b"II*\0") || tiff.starts_with(b"MM\0*"));
        // Auto Settings change a flat grey picture; without them it stays as it is
        assert_ne!(plain, make(json!({"auto": true}), "auto.jpg").unwrap());
        assert_eq!(plain, make(json!({"kind": "jpeg", "auto": false}), "same.jpg").unwrap());
        assert!(make(json!({"kind": "gif"}), "a.gif").unwrap_err().contains("gif"));
    }

    #[test]
    fn a_job_that_makes_no_sense_says_why() {
        let d = Dir::new("bad");
        std::fs::write(d.0.join("a.nef"), b"no photo").unwrap();
        let job = json!({"file": d.path("a.nef"), "look": {}, "work": d.path("work"), "jpeg": d.path("a.jpg")});
        assert!(develop(&job).is_err());
        assert!(develop(&json!({"file": "x", "work": d.path("work"), "jpeg": "y"})).unwrap_err().contains("look"));
    }
}
