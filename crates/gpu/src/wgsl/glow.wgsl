// Adds the light of Glow and Halation to the scene-linear picture, in place: `glow::add` of
// crates/pipeline/src/glow.rs. P: first and last item, width of the picture, width and height of
// the map, offset x/y, scale x/y, gain, Halation's edge (2) and tint (3), where Glow is held back (2) and what is left of it.

fn glow_axis(v: f32, n: u32) -> vec3<f32> {
    let c = clamp(v, 0.0, f32(n - 1u));
    let i = min(u32(c), n - 1u);
    return vec3<f32>(f32(i), f32(min(i + 1u, n - 1u)), c - f32(i));
}

@compute @workgroup_size(256)
fn glow_add(@builtin(global_invocation_id) id: vec3<u32>) {
    let i = pu(0u) + id.x;
    if i >= pu(1u) {
        return;
    }
    let mw = pu(3u);
    let x = glow_axis(pf(5u) + f32(i % pu(2u)) * pf(7u), mw);
    let y = glow_axis(pf(6u) + f32(i / pu(2u)) * pf(8u), pu(4u));
    let a = u32(y.x) * mw;
    let b = u32(y.y) * mw;
    let top = mix_linear(light[a + u32(x.x)], light[a + u32(x.y)], x.z);
    let bottom = mix_linear(light[b + u32(x.x)], light[b + u32(x.y)], x.z);
    let l = mix_linear(top, bottom, y.z);
    let j = 3u * i;
    let c = vec3<f32>(img[j], img[j + 1u], img[j + 2u]);
    let own = lum2020(c) * pf(9u);
    let edge = l.w * (1.0 - sstep(pf(10u), pf(11u), own));
    let k = 1.0 - (1.0 - pf(17u)) * sstep(pf(15u), pf(16u), own);
    img[j] = c.x + l.x * k + edge * pf(12u);
    img[j + 1u] = c.y + l.y * k + edge * pf(13u);
    img[j + 2u] = c.z + l.z * k + edge * pf(14u);
}

fn mix_linear(p: vec4<f32>, q: vec4<f32>, t: f32) -> vec4<f32> {
    return p + (q - p) * t;
}
