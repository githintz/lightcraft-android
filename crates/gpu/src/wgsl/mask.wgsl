// Mask evaluation (`lightcraft_pipeline::masks`): one component shape → `c`, then combined into
// the mask's alpha plane. Bindings: img (rgb, pre-exposure), log_l, aux (shape data), c, alpha.

// Position of output pixel (x, y) in long-edge units: P[4..10] = affine (a, b, c, d, e, f).
fn pos(x: u32, y: u32) -> vec2<f32> {
    let px = f32(x) + 0.5;
    let py = f32(y) + 0.5;
    return vec2<f32>(pf(4u) * px + pf(6u) * py + pf(8u), pf(5u) * px + pf(7u) * py + pf(9u));
}

// `masks::rank_of`: the rank of log luminance `l` in the `n`-entry table in aux.
fn rank_of(l: f32, n: u32) -> f32 {
    if (n < 2u || l <= aux[0]) {
        return 0.0;
    }
    for (var i = 1u; i < n; i++) {
        let a = aux[i - 1u];
        let b = aux[i];
        if (b >= l) {
            return (f32(i - 1u) + (l - a) / max(b - a, 1e-12)) / f32(n - 1u);
        }
    }
    return 1.0;
}

// P: w, h, kind, invert, affine[6], then per kind:
//   0 linear: a.xy, d.xy, |d|²         1 radial: centre.xy, cos, sin, rx, ry, feather, invert
//   2 luminance range: lo, hi, lo feather, hi feather, ev, rank table entries (0: not ranked;
//     the table in aux)
//   3 colour range: tol, gain, box count, full (selected up to), toned (OkLab boxes in aux: low
//     corner, high corner, weight on L)
//   4 brush: stroke count (stroke records + dabs in aux: see `brush_aux`)
// `masks::chromaticity` of pixel i.
fn chroma_at(i: u32) -> vec3<f32> {
    let c = vec3<f32>(img[3u * i], img[3u * i + 1u], img[3u * i + 2u]);
    return c / max(lum2020(c), 1e-6);
}

// `masks::auto_similarity`.
fn auto_similarity(l: f32, ch: vec3<f32>, rl: f32, rch: vec3<f32>) -> f32 {
    let dl = (l - rl) / AUTO_TOL_EV;
    let dc = length(ch - rch) / AUTO_TOL_CHROMA;
    return 1.0 - sstep(0.5, 1.0, sqrt(dl * dl + dc * dc));
}

@compute @workgroup_size(16, 16)
fn shape(@builtin(global_invocation_id) g: vec3<u32>) {
    shape_impl(g, false);
}

// Separate entry points keep the dab stride constant in the inner loop.
@compute @workgroup_size(16, 16)
fn shape_pressure(@builtin(global_invocation_id) g: vec3<u32>) {
    shape_impl(g, true);
}

fn shape_impl(g: vec3<u32>, varying_pressure: bool) {
    let w = pu(0u);
    let h = pu(1u);
    if (g.x >= w || g.y >= h) {
        return;
    }
    let i = g.y * w + g.x;
    let kind = pu(2u);
    var v = 0.0;
    if (kind == 0u) {
        let p = pos(g.x, g.y);
        let a = vec2<f32>(pf(10u), pf(11u));
        let d = vec2<f32>(pf(12u), pf(13u));
        let t = dot(p - a, d) / pf(14u);
        v = 1.0 - sstep(0.0, 1.0, t);
    } else if (kind == 1u) {
        let p = pos(g.x, g.y);
        let d = p - vec2<f32>(pf(10u), pf(11u));
        let co = pf(12u);
        let s = pf(13u);
        let x = d.x * co - d.y * s;
        let y = d.x * s + d.y * co;
        let qx = x / pf(14u);
        let qy = y / pf(15u);
        let r = sqrt(qx * qx + qy * qy);
        let f = pf(16u);
        v = 1.0 - sstep(1.0 - max(f, 0.01), 1.0, r);
        if (pu(17u) != 0u) {
            v = 1.0 - v;
        }
    } else if (kind == 2u) {
        let lo = pf(10u);
        let hi = pf(11u);
        var y = clamp((log_l[i] + pf(14u) + 8.0) / 12.0, 0.0, 1.0);
        if (pu(15u) != 0u) {
            y = rank_of(log_l[i], pu(15u));
        }
        v = sstep(lo - pf(12u), lo, y) * (1.0 - sstep(hi, hi + pf(13u), y));
    } else if (kind == 3u) {
        let tol = pf(10u);
        let gain = pf(11u);
        let c = vec3<f32>(img[3u * i], img[3u * i + 1u], img[3u * i + 2u]) * gain;
        var lab = oklab(c);
        if (pu(14u) != 0u) {
            lab = oklab(c / (1.0 + c));
        }
        var best = 3.402823e38;
        for (var k = 0u; k < pu(12u); k++) {
            let lo = vec3<f32>(aux[7u * k], aux[7u * k + 1u], aux[7u * k + 2u]);
            let hi = vec3<f32>(aux[7u * k + 3u], aux[7u * k + 4u], aux[7u * k + 5u]);
            // `masks::color_box_distance`: none inside the box
            let off = max(max(lo - lab, lab - hi), vec3<f32>(0.0));
            let l = aux[7u * k + 6u] * off.x;
            best = min(best, sqrt(off.y * off.y + off.z * off.z + l * l));
        }
        v = 1.0 - sstep(pf(13u), tol, best);
        // `masks::hue_first_dark`: near black a hue-first range selects nothing
        if (pu(14u) == 0u) {
            v *= sstep(0.1, 0.2, lab.x);
        }
    } else if (kind == 4u) {
        // stroke record: dab offset, dab count, r, hard, density, erase, bbox x0 y0 x1 y1, auto,
        // the edge feathered by stroke (process V16: build-up times the highest dab falloff), then the soft
        // brush (`masks::Spread`): on, core, edge width, strength, norm
        let px = f32(g.x) + 0.5;
        let py = f32(g.y) + 0.5;
        let lp = log_l[i];
        let chp = chroma_at(i);
        let stride = select(3u, 5u, varying_pressure);
        for (var k = 0u; k < pu(10u); k++) {
            let o = 17u * k;
            let auto_mask = aux[o + 10u] != 0.0;
            let by_stroke = aux[o + 11u] != 0.0;
            let spread = aux[o + 12u] != 0.0;
            if (px < aux[o + 6u] || py < aux[o + 7u] || px > aux[o + 8u] || py > aux[o + 9u]) {
                continue;
            }
            let off = u32(aux[o]);
            let cnt = u32(aux[o + 1u]);
            let stroke_r = aux[o + 2u];
            let stroke_hard = aux[o + 3u];
            var keep = 1.0;
            var edge = 0.0;
            var reach = 1.0;
            if (spread) {
                reach = aux[o + 13u] + 2.5 * aux[o + 14u];
            }
            for (var dab = 0u; dab < cnt; dab++) {
                // dab record: centre x, y, flow, and (with varying pressure) radius and hard core
                let j = off + stride * dab;
                let x = aux[j];
                let y = aux[j + 1u];
                let dx = px - x;
                let dy = py - y;
                let flow = aux[j + 2u];
                var r = stroke_r;
                var hard = stroke_hard;
                if (varying_pressure) {
                    r = aux[j + 3u];
                    hard = aux[j + 4u];
                }
                let dd = sqrt(dx * dx + dy * dy);
                if (dd > r * reach) {
                    continue;
                }
                var a = 1.0;
                if (spread) {
                    // `masks::spread_cover`: full in the core, a Gaussian beyond it
                    let t = max((dd / r - aux[o + 13u]) / aux[o + 14u], 0.0);
                    a = select(exp(-t * t), 0.0, t >= 2.5);
                } else if (dd > hard) {
                    a = 1.0 - sstep(hard, r, dd);
                }
                var sim = 1.0;
                if (auto_mask) {
                    let rx = min(u32(max(floor(x), 0.0)), w - 1u);
                    let ry = min(u32(max(floor(y), 0.0)), h - 1u);
                    let ri = ry * w + rx;
                    sim = auto_similarity(lp, chp, log_l[ri], chroma_at(ri));
                }
                if (spread) {
                    // (the stroke's coverage is its nearest dab's, built up below)
                    edge = max(edge, a * sim);
                } else if (by_stroke) {
                    // masks::feather_dab (never an Auto Mask stroke): the build-up grows by the flow,
                    // the edge keeps the highest falloff; a dab with no Flow changes neither
                    if (flow > 0.0) {
                        keep *= 1.0 - flow;
                        edge = max(edge, a);
                    }
                } else {
                    keep *= 1.0 - a * sim * flow;
                }
            }
            var sa = min(1.0 - keep, aux[o + 4u]);
            if (spread) {
                // masks::Spread::build
                sa = min((1.0 - exp(-aux[o + 15u] * edge)) / aux[o + 16u], aux[o + 4u]);
            } else if (by_stroke) {
                // masks::stroke_coverage
                sa = min((1.0 - keep) * edge, aux[o + 4u]);
            }
            if (aux[o + 5u] != 0.0) {
                v = v * (1.0 - sa);
            } else {
                v = max(v, sa);
            }
        }
    }
    if (pu(3u) != 0u) {
        v = 1.0 - v;
    }
    c[i] = v;
}

// Combine `c` into mask plane P[2]: P[3] = 0 copy, 1 add (max), 2 subtract, 3 intersect.
@compute @workgroup_size(256)
fn combine(@builtin(global_invocation_id) g: vec3<u32>, @builtin(num_workgroups) nw: vec3<u32>) {
    let i = lin_index(g, nw);
    let n = pu(0u);
    if (i >= n) {
        return;
    }
    let j = pu(2u) * n + i;
    let op = pu(3u);
    let a = alpha[j];
    let v = c[i];
    if (op == 0u) {
        alpha[j] = v;
    } else if (op == 1u) {
        alpha[j] = max(a, v);
    } else if (op == 2u) {
        alpha[j] = a * (1.0 - v);
    } else {
        alpha[j] = a * v;
    }
}

// Finish mask plane P[2]: P[3] = invert, P[4] = amount (applied when ≠ 1).
@compute @workgroup_size(256)
fn finalize(@builtin(global_invocation_id) g: vec3<u32>, @builtin(num_workgroups) nw: vec3<u32>) {
    let i = lin_index(g, nw);
    let n = pu(0u);
    if (i >= n) {
        return;
    }
    let j = pu(2u) * n + i;
    var a = alpha[j];
    if (pu(3u) != 0u) {
        a = 1.0 - a;
    }
    let amt = pf(4u);
    if (abs(amt - 1.0) > 1e-6) {
        a = a * amt;
    }
    alpha[j] = a;
}
