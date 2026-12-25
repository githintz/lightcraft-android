//! The tone curve cameras usually give the pictures they make, to take it out of one that stands in for a raw.
//!
//! A High Efficiency NEF can't be decoded: only the JPEG the camera put in it can be read, and the phone shows that of
//! any raw until the raw itself is there. Taken as the scene's light, such a picture has its mid-tones a stop or two too
//! bright, so sliders act otherwise on it than on the raw, and shots of different exposure disagree when merged.

/// The usual curve: display values (0 to 255, gamma 2.2) from [`FROM_EV`] to [`TO_EV`] stops over grey, evenly spaced.
/// The mean of the curves the camera look fits to raws of a Z 6 and a Z 8, up to about 217; above, a shoulder that
/// brings the camera's white to the sensor's.
const SHOWN: [f32; 32] = [
    13.0, 14.2, 15.5, 16.9, 18.6, 20.7, 23.0, 25.6, 28.4, 31.8, 35.8, 41.3, 47.5, 54.8, 64.2, 74.9, 86.1, 98.9, 113.0, 128.1, 143.9, 160.5, 177.7, 194.5,
    209.8, 222.4, 232.5, 240.2, 245.9, 249.9, 252.7, 254.8,
];
const FROM_EV: f32 = -7.0;
const TO_EV: f32 = 2.474;
/// Scene middle grey.
const GREY: f32 = 0.18;

/// The curve's points, `[scene, shown]`, both linear.
pub fn knots() -> &'static [[f32; 2]; 32] {
    static KNOTS: std::sync::LazyLock<[[f32; 2]; 32]> = std::sync::LazyLock::new(|| {
        std::array::from_fn(|i| [GREY * (FROM_EV + (TO_EV - FROM_EV) * i as f32 / 31.0).exp2(), (SHOWN[i] / 255.0).powf(2.2)])
    });
    &KNOTS
}

/// What to multiply a colour of shown luminance `y` with to get the scene's: the curve's inverse over `y` (exact, the
/// curve is straight between its points). White stays the scene's white.
pub fn undo(knots: &[[f32; 2]; 32], y: f32) -> f32 {
    let i = knots.partition_point(|k| k[1] < y);
    let (a, Some(b)) = (if i == 0 { [0.0, 0.0] } else { knots[i - 1] }, knots.get(i)) else { return knots[31][0] / knots[31][1] };
    let x = a[0] + (b[0] - a[0]) * (y - a[1]) / (b[1] - a[1]).max(1e-9);
    if y > 1e-9 { x / y } else { b[0] / b[1] }
}

/// What a camera multiplies a colour of the scene's luminance `x` with to show it; past the curve's end it is white.
pub fn apply(knots: &[[f32; 2]; 32], x: f32) -> f32 {
    let i = knots.partition_point(|k| k[0] < x);
    let (a, Some(b)) = (if i == 0 { [0.0, 0.0] } else { knots[i - 1] }, knots.get(i)) else { return 1.0 / x };
    let y = a[1] + (b[1] - a[1]) * (x - a[0]) / (b[0] - a[0]);
    if x > 1e-9 { y / x } else { b[1] / b[0] }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_curve_rises_and_white_stays_white() {
        assert!(knots().windows(2).all(|k| k[0][0] < k[1][0] && k[0][1] < k[1][1]));
        assert!((undo(knots(), 1.0) - 1.0).abs() < 0.02);
        assert!(undo(knots(), 0.0).is_finite() && undo(knots(), 2.0).is_finite());
        // grey is shown about a stop brighter than it is
        let shown = knots()[23][1];
        assert!(undo(knots(), shown) < 0.8);
        assert!((undo(knots(), shown) * shown - knots()[23][0]).abs() < 1e-6);
        for x in [1e-5f32, 0.003, 0.05, 0.18, 0.4, 0.9] {
            let shown = apply(knots(), x) * x;
            assert!((undo(knots(), shown) * shown / x - 1.0).abs() < 1e-3, "{x}");
        }
        assert_eq!(apply(knots(), 3.0) * 3.0, 1.0);
        assert!(apply(knots(), 0.0).is_finite());
    }
}
