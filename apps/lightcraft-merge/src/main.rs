//! One HDR set or panorama merged, or one photo developed with a preset, from the command line, by
//! the code LightCraft uses on the phone, for a program that works on a photo library on a computer
//! (one process for each job, so its memory is given back and one that fails takes nothing else down).
//!
//! Reads one job as JSON from standard input:
//!
//! ```json
//! {"command": "merge.hdr", "files": ["/a.NEF", "/b.NEF"], "params": {"deghost": "low"},
//!  "work": "/tmp/job", "preview": "/tmp/job/preview.png"}
//! ```
//!
//! With `preview`, a small preview is written there. Without it, the full-size merge is made:
//! `"dng": path, "jpeg": path, "longEdge": 4096`. `work` is a folder for the merge's own files; its
//! `library` folder is emptied. For developing a photo see [`develop`]. Prints one line of JSON, `{"info": …}` or `{"error": "…"}` (and then
//! ends with code 1). Files are only read; nothing goes over the network.

mod develop;
mod parts;
mod select;

use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use lightcraft_android::MobileSession;
use serde_json::{Value, json};

fn text<'a>(job: &'a Value, key: &str) -> Result<&'a str, String> {
    job[key].as_str().ok_or_else(|| format!("the job has no `{key}`"))
}

/// Move `from` to `to`, also to another drive.
fn move_file(from: &str, to: &str) -> Result<(), String> {
    if std::fs::rename(from, to).is_ok() {
        return Ok(());
    }
    std::fs::copy(from, to).map_err(|e| format!("can't write {to}: {e}"))?;
    std::fs::remove_file(from).map_err(|e| format!("can't remove {from}: {e}"))
}

/// A LightCraft library with nothing in it, in the job's `work` folder.
fn session(job: &Value) -> Result<(std::sync::Arc<MobileSession>, PathBuf), String> {
    let library = Path::new(text(job, "work")?).join("library");
    if library.exists() {
        std::fs::remove_dir_all(&library).map_err(|e| format!("can't empty {}: {e}", library.display()))?;
    }
    std::fs::create_dir_all(&library).map_err(|e| format!("can't make {}: {e}", library.display()))?;
    let session = MobileSession::open(library.to_string_lossy().into_owned(), false).map_err(|e| e.to_string())?;
    Ok((session, library))
}

/// Take the photo at `path` into `session`.
fn import(session: &MobileSession, path: &str) -> Result<u64, String> {
    let r = session.import(vec![path.to_owned()], false, true).map_err(|e| e.to_string())?;
    r.imported.first().copied().ok_or_else(|| format!("couldn't read {path}: {}", r.failed.first().map_or("", String::as_str)))
}

fn merge(job: &Value) -> Result<Value, String> {
    let command = text(job, "command")?;
    if !["merge.hdr", "merge.panorama", "merge.hdrPanorama"].contains(&command) {
        return Err(format!("`{command}` is no merge"));
    }
    let (session, library) = session(job)?;
    let files = job["files"].as_array().ok_or("the job has no `files`")?;
    let mut ids = Vec::new();
    for f in files {
        let path = f.as_str().ok_or("a file that is no path")?;
        // one at a time: the ids keep the photos' order
        ids.push(import(&session, path)?);
    }
    let mut params = if job["params"].is_object() { job["params"].clone() } else { json!({}) };
    params["ids"] = json!(ids);
    let preview = job["preview"].as_str();
    if let Some(p) = preview {
        params["preview"] = json!(true);
        params["previewPath"] = json!(p);
    }
    let info = session.execute(command.to_owned(), params.to_string()).map_err(|e| e.to_string())?;
    let info: Value = serde_json::from_str(&info).map_err(|e| e.to_string())?;
    if preview.is_none() {
        let id = info["id"].as_u64().ok_or("the merge made no file")?;
        let edge = job["longEdge"].as_u64().unwrap_or(4096);
        let out = session.export(id, json!({"format": "jpeg", "quality": 90, "longEdge": edge}).to_string()).map_err(|e| e.to_string())?;
        let jpeg = text(job, "jpeg")?;
        std::fs::write(jpeg, &out.bytes).map_err(|e| format!("can't write {jpeg}: {e}"))?;
        move_file(info["path"].as_str().ok_or("the merge made no file")?, text(job, "dng")?)?;
    }
    drop(session);
    // (left behind it would only take space)
    let _ = std::fs::remove_dir_all(&library);
    Ok(info)
}

fn main() -> ExitCode {
    let mut input = String::new();
    let result = std::io::stdin()
        .read_to_string(&mut input)
        .map_err(|e| e.to_string())
        .and_then(|_| serde_json::from_str::<Value>(&input).map_err(|e| format!("the job isn't JSON: {e}")))
        .and_then(|job| match job["command"].as_str() {
            Some("develop") => develop::develop(&job),
            Some("develop.selects") => develop::selects(&job),
            _ => merge(&job),
        });
    match result {
        Ok(info) => {
            println!("{}", json!({ "info": info }));
            ExitCode::SUCCESS
        }
        Err(e) => {
            println!("{}", json!({ "error": e }));
            ExitCode::FAILURE
        }
    }
}
