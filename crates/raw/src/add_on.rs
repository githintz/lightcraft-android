//! Decoders from outside this crate. An app may bring one for files this crate recognises but can't decode: it
//! hands over the same file in a form that is decoded here (the samples stored plainly), so white balance, crop,
//! colour and lens data are read by the usual code. LightCraft itself comes with none.

use std::sync::OnceLock;

/// `(file, samples)` → the file in a form this crate decodes; `None` when it isn't one of the add-on's; an error (why)
/// when it is one but can't be decoded. With `samples` false only the headers count: the samples may be anything
/// that looks like a picture.
pub type Plain = fn(&[u8], bool) -> Option<Result<Vec<u8>, String>>;

static ADD_ON: OnceLock<(&'static str, Plain)> = OnceLock::new();

/// Use `plain` from here on, known as `name`: photos that were looked at without it are looked at again
/// (`lightcraft_catalog::Photo::preview_only_stale`), so a new version of it needs a new name. Only the first one
/// counts; false when there is one already.
pub fn set_add_on(name: &'static str, plain: Plain) -> bool {
    ADD_ON.set((name, plain)).is_ok()
}

/// The add-on's name, when the app brought one ([`set_add_on`]).
pub fn add_on() -> Option<&'static str> {
    ADD_ON.get().map(|a| a.0)
}

/// `bytes` as the add-on gives them, when they are its.
pub(crate) fn plain(bytes: &[u8], samples: bool) -> Option<crate::Result<Vec<u8>>> {
    (ADD_ON.get()?.1)(bytes, samples).map(|r| r.map_err(crate::RawError::Unsupported))
}
