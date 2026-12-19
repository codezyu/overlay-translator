// src/b64.ts
var ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
var TABLE = new Int8Array(256).fill(-1);
for (let i = 0; i < 64; i++) TABLE[ALPHABET.charCodeAt(i)] = i;
function b64DecodeStrict(raw) {
  let payload = raw.trim();
  if (payload.startsWith("data:")) {
    const comma = payload.indexOf(",");
    if (comma < 0) return null;
    payload = payload.slice(comma + 1);
  }
  let dataLen = payload.length;
  while (dataLen > 0 && payload.charCodeAt(dataLen - 1) === 61) dataLen--;
  if (payload.length - dataLen > 2 || payload.length % 4 !== 0) return null;
  const out = new Uint8Array(Math.floor(dataLen * 3 / 4));
  let n = 0, val = 0, bits = 0;
  for (let i = 0; i < dataLen; i++) {
    const c = payload.charCodeAt(i);
    const d = c < 256 ? TABLE[c] : -1;
    if (d < 0) return null;
    val = (val << 6 | d) & 16777215;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      out[n++] = val >> bits & 255;
    }
  }
  return out.subarray(0, n);
}

// ../../model/src/zonos3/registries/generation.json
var generation_default = {
  description: "Request defaults and limits of every server and the studio (zonos3.generation). sample_rate: the API's audio rate (Hz). sampling: the v2 sampling defaults (servers/api/openapi.yaml repeats them; model/tests/test_generation.py keeps the two equal). silence_prefill_frames: the server default length (ZONOS3_SILENCE_PREFILL_FRAMES overrides it) and the longest a request may ask for. decode_context_frames: the reference tail decoded ahead of the stream when a request leaves decode_context_frames unset or 0. reference_max_frames: the reference prefix of the GGUF servers (60 s at the dual codec's 2940-sample hop; longer reference codes keep their first frames). max_frames: the GGUF servers' default frame budget (--max). audio_max_seconds: the longest reference clip, upload and speech-edit clip. stream_codebooks: the prefix stream's early partial-frame decode defaults (request fields stream_codebooks / stream_codebooks_scope): a frame is decoded once its first `default` codebooks arrived, for the `scope` chunks (first: the first chunk only; all: every chunk); default = n_codebooks decodes complete frames only. output_limit_dbfs: the knee k of the soft limiter every server applies after the decoder's output gain: samples at or below it pass unchanged, louder ones bend smoothly into full scale, sign(x) (k + (1 - k) tanh((|x| - k) / (1 - k))).",
  sample_rate: 44100,
  sampling: {
    temperature: 0.75,
    topk: 80,
    top_p: 0.69,
    min_p: 0,
    repetition_penalty: 2.4,
    repetition_window: 96,
    repetition_codebooks: 6
  },
  silence_prefill_frames: { default: 3, max: 30 },
  decode_context_frames: 30,
  reference_max_frames: 900,
  max_frames: 2e3,
  audio_max_seconds: { reference: 60, upload: 600, edit: 150 },
  stream_codebooks: { default: 1, scope: "first" },
  output_limit_dbfs: -1
};

// src/generation.ts
var SAMPLE_RATE = generation_default.sample_rate;
var SAMPLING = Object.freeze({ ...generation_default.sampling });
var SILENCE_PREFILL_DEFAULT_FRAMES = generation_default.silence_prefill_frames.default;
var SILENCE_PREFILL_MAX_FRAMES = generation_default.silence_prefill_frames.max;
var DECODE_CONTEXT_FRAMES = generation_default.decode_context_frames;
var REFERENCE_MAX_FRAMES = generation_default.reference_max_frames;
var MAX_FRAMES = generation_default.max_frames;
var STREAM_CODEBOOKS = generation_default.stream_codebooks.default;
var STREAM_CODEBOOKS_SCOPE = generation_default.stream_codebooks.scope;
var CONTEXT_CAPACITY = MAX_FRAMES + 4096;
var REFERENCE_AUDIO_MAX_SECONDS = generation_default.audio_max_seconds.reference;
var EDIT_MAX_SECONDS = generation_default.audio_max_seconds.edit;
var OUTPUT_LIMIT_DBFS = generation_default.output_limit_dbfs;

// src/gpu/weights.ts
var CACHE_NAME = "zonos3-web-models-v6";
var pruned = null;
function modelsBaseUrl() {
  const loc = typeof location === "undefined" ? void 0 : location;
  const q = loc ? new URLSearchParams(loc.search).get("models") : null;
  if (q) return q.endsWith("/") ? q : q + "/";
  return new URL("/models/", loc?.origin ?? "http://localhost/").href;
}
async function cachedFetch(url, onBytes, useCache = true) {
  if (useCache && typeof caches !== "undefined") {
    await (pruned ??= caches.keys().then((ks) => Promise.all(ks.filter((k) => (k.startsWith("zonos3-web-models-") || k.startsWith("zonos3-models-")) && k !== CACHE_NAME).map((k) => caches.delete(k)))).then(() => {
    }));
  }
  const cache = useCache && typeof caches !== "undefined" ? await caches.open(CACHE_NAME) : null;
  const hit = cache ? await cache.match(url) : void 0;
  if (hit) {
    const buf = await hit.arrayBuffer();
    onBytes(buf.byteLength, false);
    return buf;
  }
  const res = await fetch(url);
  if (!res.ok || !res.body) throw new Error(`failed to fetch ${url}: ${res.status}`);
  const len = Number(res.headers.get("content-length") ?? 0);
  const reader = res.body.getReader();
  const chunks = [];
  let got = 0;
  for (; ; ) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    got += value.byteLength;
    onBytes(value.byteLength, true);
  }
  if (len && got !== len) throw new Error(`failed to fetch ${url}: truncated (${got}/${len})`);
  const out = new Uint8Array(got);
  let o = 0;
  for (const c of chunks) {
    out.set(c, o);
    o += c.byteLength;
  }
  if (cache) {
    try {
      await cache.put(url, new Response(out.slice().buffer, { headers: { "content-type": "application/octet-stream" } }));
    } catch (e) {
      console.warn(`zonos3-web: not caching ${url}:`, e);
    }
  }
  return out.buffer;
}
async function fetchJson(url) {
  const res = await fetch(url);
  if (!res.ok) throw new Error(`failed to fetch ${url}: ${res.status}`);
  return res.json();
}
function modelBytes(man) {
  let n = 0;
  for (const ti of Object.values(man.tensors)) n += ti.nbytes + (ti.scales_nbytes ?? 0);
  return n;
}
var manifests = /* @__PURE__ */ new Map();
function fetchManifest(dir, name) {
  let m = manifests.get(dir);
  if (!m) {
    m = fetchJson(dir + "manifest.json").then((man) => {
      if (man.format !== "zonos3-web-v1") throw new Error(`bad manifest format for ${name}`);
      return man;
    });
    m.catch(() => manifests.delete(dir));
    manifests.set(dir, m);
  }
  return m;
}
async function loadModel(gpu, baseUrl, name, onProgress2, useCache = true) {
  const dir = new URL(name + "/", baseUrl).href;
  const man = await fetchManifest(dir, name);
  const byShard = man.shards.map(() => []);
  for (const [tn, ti] of Object.entries(man.tensors)) byShard[ti.shard].push([tn, ti]);
  const total = modelBytes(man);
  let loaded = 0;
  let shardBytes = 0;
  let shardGot = 0;
  let fetched = 0;
  const report = () => onProgress2?.({ model: name, loaded: Math.min(loaded + Math.min(shardGot, shardBytes), total), total, fetched });
  report();
  const t = /* @__PURE__ */ new Map();
  const host = /* @__PURE__ */ new Map();
  const dev = gpu.device;
  const upload = (data, off, n, label) => {
    const b = dev.createBuffer({ size: Math.max(16, Math.ceil(n / 16) * 16), usage: GPUBufferUsage.STORAGE | GPUBufferUsage.COPY_DST | GPUBufferUsage.COPY_SRC, label });
    dev.queue.writeBuffer(b, 0, data, off, Math.ceil(n / 4) * 4);
    return b;
  };
  for (let s = 0; s < man.shards.length; s++) {
    shardBytes = byShard[s].reduce((a, [, ti]) => a + ti.nbytes + (ti.scales_nbytes ?? 0), 0);
    shardGot = 0;
    const data = await cachedFetch(dir + man.shards[s], (n, network) => {
      shardGot += n;
      if (network) fetched += n;
      report();
    }, useCache);
    loaded += shardBytes;
    shardGot = 0;
    for (const [tn, ti] of byShard[s]) {
      if (ti.host) {
        host.set(tn, new Float32Array(data.slice(ti.offset, ti.offset + ti.nbytes)));
        continue;
      }
      const g = { buf: upload(data, ti.offset, ti.nbytes, tn), dtype: ti.dtype, shape: ti.shape };
      if (ti.dtype === "q8" || ti.dtype === "q4") g.scales = upload(data, ti.scales_offset, ti.scales_nbytes, tn + ".scales");
      t.set(tn, g);
    }
    report();
  }
  await dev.queue.onSubmittedWorkDone();
  return {
    meta: man.meta,
    t,
    host,
    get(n) {
      const v = t.get(n);
      if (!v) throw new Error(`${name}: missing tensor '${n}'`);
      return v;
    },
    has(n) {
      return t.has(n);
    }
  };
}

// src/gpu/kernels/common.wgsl?raw
var common_default = "// Shared helpers, prepended to every kernel.\nstruct Dyn { a: u32, b: u32, c: u32, d: u32 }\n\nfn erf_as(x: f32) -> f32 {\n  // Abramowitz & Stegun 7.1.26\n  let a = abs(x);\n  let t = 1.0 / (1.0 + 0.3275911 * a);\n  let y = 1.0 - (((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t) * exp(-a * a);\n  return select(y, -y, x < 0.0);\n}\n\nfn tanh_c(x: f32) -> f32 {\n  let c = clamp(x, -15.0, 15.0);\n  let e = exp(-2.0 * abs(c));\n  let t = (1.0 - e) / (1.0 + e);\n  return select(t, -t, c < 0.0);\n}\n\nfn silu(x: f32) -> f32 { return x / (1.0 + exp(-x)); }\nfn sigmoid(x: f32) -> f32 { return 1.0 / (1.0 + exp(-x)); }\nfn gelu_erf(x: f32) -> f32 { return 0.5 * x * (1.0 + erf_as(x * 0.70710678118654752)); }\nfn new_gelu(x: f32) -> f32 { return 0.5 * x * (1.0 + tanh_c(0.7978845608028654 * (x + 0.044715 * (x * x * x)))); }\n\nfn act(x: f32, code: u32, cap: f32) -> f32 {\n  switch code {\n    case 1u: { return silu(x); }\n    case 2u: { return gelu_erf(x); }\n    case 3u: { return max(x, 0.0); }\n    case 4u: { return tanh_c(x); }\n    case 5u: { return cap * tanh_c(x / cap); }\n    case 6u: { return new_gelu(x); }\n    default: { return x; }\n  }\n}\n\n// Round to the nearest BF16 value (ties to even), returned as f32: ggml_compute_fp32_to_bf16 for finite x.\nfn bf16r(x: f32) -> f32 {\n  let u = bitcast<u32>(x);\n  return bitcast<f32>((u + 0x7fffu + ((u >> 16u) & 1u)) & 0xffff0000u);\n}\n\nfn unpack_i8(w: u32) -> vec4<f32> {\n  return vec4<f32>(\n    f32(bitcast<i32>(w << 24u) >> 24u),\n    f32(bitcast<i32>(w << 16u) >> 24u),\n    f32(bitcast<i32>(w << 8u) >> 24u),\n    f32(bitcast<i32>(w) >> 24u));\n}\n\n// q4_0: u32 word w of a 16-byte block holds elements 4w..4w+3 (low nibbles) and 16+4w..16+4w+3 (high nibbles).\nfn unpack_q4_lo(w: u32) -> vec4<f32> {\n  return vec4<f32>(f32(w & 15u), f32((w >> 8u) & 15u), f32((w >> 16u) & 15u), f32((w >> 24u) & 15u)) - vec4<f32>(8.0);\n}\nfn unpack_q4_hi(w: u32) -> vec4<f32> {\n  return vec4<f32>(f32((w >> 4u) & 15u), f32((w >> 12u) & 15u), f32((w >> 20u) & 15u), f32(w >> 28u)) - vec4<f32>(8.0);\n}\n";

// src/gpu/device.ts
var kernelSources = { "./kernels/zac_embed.wgsl": "// Codec RVQ lookup; idx i32 [10][F], tables f16 pairs (row stride C/2), t < n.\n// mode 0 (semantic): outp[y_off + t*C + c] = tables[idx[0][t]][c] + bias[c]\n// mode 1 (residual, in place): outp[y_off + t*C + c] += sum_{cb=1..9} tables[(cb-1)*4096 + idx[cb][t]][c] + bias[c]\n//   (bias = the sum of the 9 out_proj biases). A missing residual code (idx -1, early partial-frame decode) leaves its\n//   codebook's term out: no table row, and its own bias biases[(cb-1)*C + c] comes off the sum. Complete codes take\n//   the same operations as without the branch (bit-identical).\n// rows_dyn != 0: rows at or past dyn.b * rows_dyn valid rows exit.\nstruct P { n: u32, C: u32, F: u32, y_off: u32, mode: u32, rows_dyn: u32 }\n@group(0) @binding(0) var<storage, read> idx: array<i32>;\n@group(0) @binding(1) var<storage, read> tables: array<u32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(4) var<storage, read> biases: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.y;\n  let pr = wid.x * 256u + lid;\n  let hw = p.C >> 1u;\n  if (t >= p.n || pr >= hw || (p.rows_dyn != 0u && t >= dyn.b * p.rows_dyn)) { return; }\n  let o = p.y_off + t * p.C + 2u * pr;\n  var s = vec2f(bias[2u * pr], bias[2u * pr + 1u]);\n  if (p.mode == 0u) {\n    s += unpack2x16float(tables[u32(idx[t]) * hw + pr]);\n  } else {\n    var acc = vec2f(0.0);\n    for (var cb = 1u; cb < 10u; cb++) {\n      let code = idx[cb * p.F + t];\n      if (code >= 0) {\n        let row = (cb - 1u) * 4096u + u32(code);\n        acc += unpack2x16float(tables[row * hw + pr]);\n      } else {\n        let b = (cb - 1u) * p.C + 2u * pr;\n        s -= vec2f(biases[b], biases[b + 1u]);\n      }\n    }\n    s += acc + vec2f(outp[o], outp[o + 1u]);\n  }\n  outp[o] = s.x;\n  outp[o + 1u] = s.y;\n}\n", "./kernels/moe_down.wgsl": "// out[t][o] = sum_j wts[t][j] * (Wd[sel[t][j]][o] . hbuf[t][j]); q4_0 Wd [64][256][1536] (48 blocks = 192 u32 per row).\n@group(0) @binding(0) var<storage, read> hbuf: array<f32>;\n@group(0) @binding(1) var<storage, read> sel: array<u32>;\n@group(0) @binding(2) var<storage, read> wts: array<f32>;\n@group(0) @binding(3) var<storage, read> dq: array<u32>;\n@group(0) @binding(4) var<storage, read> ds: array<f32>;\n@group(0) @binding(5) var<storage, read_write> outp: array<f32>;\n\nvar<workgroup> hs: array<f32, 3072>;\nvar<workgroup> red: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.z;\n  for (var m = 0u; m < 12u; m++) { hs[lid + 256u * m] = hbuf[t * 3072u + lid + 256u * m]; }\n  workgroupBarrier();\n  let r = wid.x * 8u + (lid >> 5u);\n  let lane = lid & 31u;\n  var total = 0.0;\n  for (var j = 0u; j < 2u; j++) {\n    let row = sel[t * 2u + j] * 256u + r;\n    var s = 0.0;\n    for (var u = lane; u < 192u; u += 32u) {\n      let hb = j * 1536u + (u >> 2u) * 32u + (u & 3u) * 4u;\n      let lo = vec4f(hs[hb], hs[hb + 1u], hs[hb + 2u], hs[hb + 3u]);\n      let hi = vec4f(hs[hb + 16u], hs[hb + 17u], hs[hb + 18u], hs[hb + 19u]);\n      let q = dq[row * 192u + u];\n      s += ds[row * 48u + (u >> 2u)] * (dot(unpack_q4_lo(q), lo) + dot(unpack_q4_hi(q), hi));\n    }\n    red[lid] = s;\n    workgroupBarrier();\n    for (var st = 16u; st > 0u; st >>= 1u) {\n      if (lane < st) { red[lid] += red[lid + st]; }\n      workgroupBarrier();\n    }\n    if (lane == 0u) { total += red[lid] * wts[t * 2u + j]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) { outp[t * 256u + r] = total; }\n}\n", "./kernels/common.wgsl": "// Shared helpers, prepended to every kernel.\nstruct Dyn { a: u32, b: u32, c: u32, d: u32 }\n\nfn erf_as(x: f32) -> f32 {\n  // Abramowitz & Stegun 7.1.26\n  let a = abs(x);\n  let t = 1.0 / (1.0 + 0.3275911 * a);\n  let y = 1.0 - (((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t) * exp(-a * a);\n  return select(y, -y, x < 0.0);\n}\n\nfn tanh_c(x: f32) -> f32 {\n  let c = clamp(x, -15.0, 15.0);\n  let e = exp(-2.0 * abs(c));\n  let t = (1.0 - e) / (1.0 + e);\n  return select(t, -t, c < 0.0);\n}\n\nfn silu(x: f32) -> f32 { return x / (1.0 + exp(-x)); }\nfn sigmoid(x: f32) -> f32 { return 1.0 / (1.0 + exp(-x)); }\nfn gelu_erf(x: f32) -> f32 { return 0.5 * x * (1.0 + erf_as(x * 0.70710678118654752)); }\nfn new_gelu(x: f32) -> f32 { return 0.5 * x * (1.0 + tanh_c(0.7978845608028654 * (x + 0.044715 * (x * x * x)))); }\n\nfn act(x: f32, code: u32, cap: f32) -> f32 {\n  switch code {\n    case 1u: { return silu(x); }\n    case 2u: { return gelu_erf(x); }\n    case 3u: { return max(x, 0.0); }\n    case 4u: { return tanh_c(x); }\n    case 5u: { return cap * tanh_c(x / cap); }\n    case 6u: { return new_gelu(x); }\n    default: { return x; }\n  }\n}\n\n// Round to the nearest BF16 value (ties to even), returned as f32: ggml_compute_fp32_to_bf16 for finite x.\nfn bf16r(x: f32) -> f32 {\n  let u = bitcast<u32>(x);\n  return bitcast<f32>((u + 0x7fffu + ((u >> 16u) & 1u)) & 0xffff0000u);\n}\n\nfn unpack_i8(w: u32) -> vec4<f32> {\n  return vec4<f32>(\n    f32(bitcast<i32>(w << 24u) >> 24u),\n    f32(bitcast<i32>(w << 16u) >> 24u),\n    f32(bitcast<i32>(w << 8u) >> 24u),\n    f32(bitcast<i32>(w) >> 24u));\n}\n\n// q4_0: u32 word w of a 16-byte block holds elements 4w..4w+3 (low nibbles) and 16+4w..16+4w+3 (high nibbles).\nfn unpack_q4_lo(w: u32) -> vec4<f32> {\n  return vec4<f32>(f32(w & 15u), f32((w >> 8u) & 15u), f32((w >> 16u) & 15u), f32((w >> 24u) & 15u)) - vec4<f32>(8.0);\n}\nfn unpack_q4_hi(w: u32) -> vec4<f32> {\n  return vec4<f32>(f32((w >> 4u) & 15u), f32((w >> 12u) & 15u), f32((w >> 20u) & 15u), f32(w >> 28u)) - vec4<f32>(8.0);\n}\n", "./kernels/matvec_glu.wgsl": "// y[o] = (Wu[o] . x) * silu(Wg[o] . x)\nstruct P { O: u32, I: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> Wu: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read> Wg: array<vec4<u32>>;\n@group(0) @binding(3) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> ru: array<f32, 256>;\nvar<workgroup> rg: array<f32, 256>;\n\nfn dot8(w: vec4<u32>, xb: u32) -> f32 {\n  let a = unpack2x16float(w.x); let b = unpack2x16float(w.y);\n  let c = unpack2x16float(w.z); let d = unpack2x16float(w.w);\n  return a.x * x[xb] + a.y * x[xb + 1u] + b.x * x[xb + 2u] + b.y * x[xb + 3u]\n       + c.x * x[xb + 4u] + c.y * x[xb + 5u] + d.x * x[xb + 6u] + d.y * x[xb + 7u];\n}\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let lane = lid & 31u;\n  let o = (wid.x + wid.y * nwg.x) * 8u + (lid >> 5u);\n  var su = 0.0;\n  var sg = 0.0;\n  if (o < p.O) {\n    let n8 = p.I / 8u;\n    for (var j = lane; j < n8; j += 32u) {\n      su += dot8(Wu[o * n8 + j], j * 8u);\n      sg += dot8(Wg[o * n8 + j], j * 8u);\n    }\n  }\n  ru[lid] = su;\n  rg[lid] = sg;\n  workgroupBarrier();\n  for (var st = 16u; st > 0u; st >>= 1u) {\n    if (lane < st) { ru[lid] += ru[lid + st]; rg[lid] += rg[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u && o < p.O) { y[o] = ru[lid] * silu(rg[lid]); }\n}\n", "./kernels/ssl_attention_bf16.wgsl": "// SSL teacher self-attention (16 heads x 64, Shaw relative bias) at the native BF16 autocast boundaries\n// (ssl-encoder.cpp build_graph): content = bf16(q.k), score = bf16(bf16(content) * scale), rel = bf16(bf16(dist.q) *\n// scale), score = bf16(score + rel[clamp(j - i, -64, 8) + 64]); F32 softmax over all T keys; the probabilities are\n// rounded to bf16 as the BF16 value matmul reads them and out = bf16(sum_j p_j * v_j). q, k, v and dist hold bf16\n// values. One 64-thread workgroup per (query row, head); T <= 1024.\nstruct P { T: u32, scale: f32 }\n@group(0) @binding(0) var<storage, read> qb: array<f32>;\n@group(0) @binding(1) var<storage, read> kb: array<f32>;\n@group(0) @binding(2) var<storage, read> vb: array<f32>;\n@group(0) @binding(3) var<storage, read> dist: array<f32>;\n@group(0) @binding(4) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> qs: array<f32, 64>;\nvar<workgroup> rb: array<f32, 73>;\nvar<workgroup> sc: array<f32, 1024>;\nvar<workgroup> red: array<f32, 64>;\n\n@compute @workgroup_size(64)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) s: u32) {\n  let id = wid.x + wid.y * nwg.x;\n  if (id >= p.T * 16u) { return; }\n  let qi = id / 16u;\n  let h = id - qi * 16u;\n  let qo = qi * 1024u + h * 64u;\n  qs[s] = qb[qo + s];\n  workgroupBarrier();\n  for (var r = s; r < 73u; r += 64u) {\n    var d = 0.0;\n    for (var c = 0u; c < 64u; c++) { d += dist[r * 64u + c] * qs[c]; }\n    rb[r] = bf16r(bf16r(d) * p.scale);\n  }\n  workgroupBarrier();\n  var mx = -3.0e38;\n  for (var j = s; j < p.T; j += 64u) {\n    let base = j * 1024u + h * 64u;\n    var qk = 0.0;\n    for (var d = 0u; d < 64u; d++) { qk += qs[d] * kb[base + d]; }\n    let ri = u32(clamp(i32(j) - i32(qi), -64, 8) + 64);\n    let v = bf16r(bf16r(bf16r(qk) * p.scale) + rb[ri]);\n    sc[j] = v;\n    mx = max(mx, v);\n  }\n  red[s] = mx;\n  workgroupBarrier();\n  for (var st = 32u; st > 0u; st >>= 1u) {\n    if (s < st) { red[s] = max(red[s], red[s + st]); }\n    workgroupBarrier();\n  }\n  let M = red[0];\n  workgroupBarrier();\n  var sum = 0.0;\n  for (var j = s; j < p.T; j += 64u) {\n    let e = exp(sc[j] - M);\n    sc[j] = e;\n    sum += e;\n  }\n  red[s] = sum;\n  workgroupBarrier();\n  for (var st = 32u; st > 0u; st >>= 1u) {\n    if (s < st) { red[s] += red[s + st]; }\n    workgroupBarrier();\n  }\n  let inv = 1.0 / red[0];\n  for (var j = s; j < p.T; j += 64u) { sc[j] = bf16r(sc[j] * inv); }\n  workgroupBarrier();\n  var o = 0.0;\n  for (var j = 0u; j < p.T; j++) { o += sc[j] * vb[j * 1024u + h * 64u + s]; }\n  outp[qo + s] = bf16r(o);\n}\n", "./kernels/rope_kv.wgsl": "// Split a fused qkv row into heads; optional per-head RMS norm (+ temp on q); interleaved RoPE from a\n// [pos][hd] (cos, sin) table on q and k; q -> q buffer, k/v -> KV store row (pos % ring).\n// One 64-thread workgroup per (row, head slot); slots = nh q heads, nkv k heads, nkv v heads.\n// hd <= 64: threads d >= hd read 0, join every barrier and never write.\n// Dynamic mode: pos = dyn.a * pos_mul + i, valid rows = dyn.b * pos_mul. rnd != 0: roped q/k rounded to bf16.\nstruct P {\n  n: u32, nh: u32, nkv: u32, in_stride: u32, qk_norm: u32, has_temp: u32, eps: f32, ring: u32,\n  pos_dyn: u32, pos0: u32, n_dyn: u32, hd: u32, pos_mul: u32, rnd: u32,\n}\n@group(0) @binding(0) var<storage, read> qkv: array<f32>;\n@group(0) @binding(1) var<storage, read> temp: array<f32>;\n@group(0) @binding(2) var<storage, read> rope: array<f32>;\n@group(0) @binding(3) var<storage, read_write> qo: array<f32>;\n@group(0) @binding(4) var<storage, read_write> kc: array<f32>;\n@group(0) @binding(5) var<storage, read_write> vc: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> xs: array<f32, 64>;\nvar<workgroup> red: array<f32, 64>;\n\n@compute @workgroup_size(64)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) d: u32) {\n  let slots = p.nh + 2u * p.nkv;\n  let id = wid.x + wid.y * nwg.x;\n  if (id >= p.n * slots) { return; }\n  let i = id / slots;\n  let sl = id - i * slots;\n  let nvalid = select(p.n, dyn.b * p.pos_mul, p.n_dyn != 0u);\n  if (i >= nvalid) { return; }\n  let hd = p.hd;\n  let live = d < hd;\n  let pos = select(p.pos0, dyn.a * p.pos_mul, p.pos_dyn != 0u) + i;\n  let row = pos % p.ring;\n  let base = i * p.in_stride + sl * hd;\n  var x = select(0.0, qkv[base + min(d, hd - 1u)], live);\n  if (sl >= p.nh + p.nkv) {\n    if (live) { vc[(row * p.nkv + (sl - p.nh - p.nkv)) * hd + d] = x; }\n    return;\n  }\n  if (p.qk_norm != 0u) {\n    red[d] = x * x;\n    workgroupBarrier();\n    for (var st = 32u; st > 0u; st >>= 1u) {\n      if (d < st) { red[d] += red[d + st]; }\n      workgroupBarrier();\n    }\n    x = x * inverseSqrt(red[0] / f32(hd) + p.eps);\n  }\n  if (sl < p.nh && p.has_temp != 0u) { x *= temp[sl]; }\n  xs[d] = x;\n  workgroupBarrier();\n  if (!live) { return; }\n  let pr = d >> 1u;\n  let c = rope[pos * hd + 2u * pr];\n  let sn = rope[pos * hd + 2u * pr + 1u];\n  let x0 = xs[2u * pr];\n  let x1 = xs[2u * pr + 1u];\n  var o = select(x1 * c + x0 * sn, x0 * c - x1 * sn, (d & 1u) == 0u);\n  if (p.rnd != 0u) { o = bf16r(o); }\n  if (sl < p.nh) {\n    qo[(i * p.nh + sl) * hd + d] = o;\n  } else {\n    kc[(row * p.nkv + (sl - p.nh)) * hd + d] = o;\n  }\n}\n", "./kernels/lora_vec.wgsl": "// Decode-row LoRA side path in one dispatch: y[y_off + o] += U[o] . (D . x), D f16 [K][I], U f16 [O][K].\n// Every workgroup recomputes t = D . x (K x I MACs, 256 / K lanes per rank row) before its 256 outputs.\n// K a power of two in 8..256; I even, I <= 2048.\nstruct P { O: u32, I: u32, K: u32, y_off: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> D: array<u32>;\n@group(0) @binding(2) var<storage, read> U: array<vec4<u32>>;\n@group(0) @binding(3) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> xs: array<f32, 2048>;\nvar<workgroup> red: array<f32, 256>;\nvar<workgroup> ts: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  for (var i = lid; i < p.I; i += 256u) { xs[i] = x[i]; }\n  workgroupBarrier();\n  let lanes = 256u / p.K;\n  let k = lid / lanes;\n  let lane = lid - k * lanes;\n  let i2 = p.I / 2u;\n  var s = 0.0;\n  for (var i = lane; i < i2; i += lanes) {\n    let w = unpack2x16float(D[k * i2 + i]);\n    s += w.x * xs[2u * i] + w.y * xs[2u * i + 1u];\n  }\n  red[lid] = s;\n  workgroupBarrier();\n  for (var st = lanes >> 1u; st > 0u; st >>= 1u) {\n    if (lane < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) { ts[k] = red[lid]; }\n  workgroupBarrier();\n  let o = wid.x * 256u + lid;\n  if (o >= p.O) { return; }\n  let k8 = p.K / 8u;\n  var acc = 0.0;\n  for (var j = 0u; j < k8; j++) {\n    let w = U[o * k8 + j];\n    let b = j * 8u;\n    acc += dot(vec4f(unpack2x16float(w.x), unpack2x16float(w.y)), vec4f(ts[b], ts[b + 1u], ts[b + 2u], ts[b + 3u])) +\n           dot(vec4f(unpack2x16float(w.z), unpack2x16float(w.w)), vec4f(ts[b + 4u], ts[b + 5u], ts[b + 6u], ts[b + 7u]));\n  }\n  y[p.y_off + o] += acc;\n}\n", "./kernels/gemm_skinny.wgsl": "// Skinny implicit-GEMM causal conv / linear for small T: 16(T) x 64(O) output tile, 256 threads x 4 outputs,\n// K-step 32. Same math, params and bindings as gemm.wgsl; weights are read 8 f16 per vec4<u32> (IC % 32 == 0).\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<f32>;\n@group(0) @binding(1) var<storage, read> Wt: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> Xs: array<array<f32, 16>, 32>;   // [r][t]\nvar<workgroup> Ws: array<array<f32, 65>, 32>;   // [r][o], padded\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let o0 = wid.x * 64u;\n  let t0 = wid.y * 16u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  let tx = lid & 15u;\n  let ty = lid >> 4u;\n  var acc: array<f32, 4>;\n  for (var b = 0u; b < 4u; b++) { acc[b] = 0.0; }\n  let RR = p.K * p.IC;\n  for (var r0 = 0u; r0 < RR; r0 += 32u) {\n    let k = r0 / p.IC;\n    let i0 = r0 - k * p.IC;\n    let t = t0 + ty;\n    let xr = tx * 2u;\n    if (t < p.T) {\n      let base = p.x_off + (t + k * p.d) * p.x_stride + i0 + xr;\n      Xs[xr][ty] = X[base];\n      Xs[xr + 1u][ty] = X[base + 1u];\n    } else {\n      Xs[xr][ty] = 0.0;\n      Xs[xr + 1u][ty] = 0.0;\n    }\n    let col = lid >> 2u;\n    let part = (lid & 3u) * 8u;\n    let o = o0 + col;\n    var w = vec4<u32>(0u);\n    if (o < p.O) { w = Wt[((k * p.O + o) * p.IC + i0 + part) >> 3u]; }\n    let a = unpack2x16float(w.x); let b2 = unpack2x16float(w.y);\n    let c = unpack2x16float(w.z); let d = unpack2x16float(w.w);\n    Ws[part][col] = a.x; Ws[part + 1u][col] = a.y; Ws[part + 2u][col] = b2.x; Ws[part + 3u][col] = b2.y;\n    Ws[part + 4u][col] = c.x; Ws[part + 5u][col] = c.y; Ws[part + 6u][col] = d.x; Ws[part + 7u][col] = d.y;\n    workgroupBarrier();\n    for (var r = 0u; r < 32u; r++) {\n      let x = Xs[r][ty];\n      acc[0] += x * Ws[r][tx]; acc[1] += x * Ws[r][tx + 16u];\n      acc[2] += x * Ws[r][tx + 32u]; acc[3] += x * Ws[r][tx + 48u];\n    }\n    workgroupBarrier();\n  }\n  let t = t0 + ty;\n  if (t >= p.T) { return; }\n  for (var b = 0u; b < 4u; b++) {\n    let o = o0 + tx + 16u * b;\n    if (o >= p.O) { continue; }\n    var y = acc[b];\n    if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n    y = act(y, p.act, p.cap);\n    if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n    if ((p.flags & 4u) != 0u) { y += shf[o]; }\n    y *= p.alpha;\n    if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n    Y[p.y_off + t * p.y_stride + o] = y;\n  }\n}\n", "./kernels/gemm_f32.wgsl": "// gemm.wgsl with f32 weights: 64x64 output tile, 16x16 threads x 4x4 outputs, K-step 16.\n// acc[t][o] = sum_k sum_i X[x_off + (t + k*d)*x_stride + i] * W[(k*O + o)*IC + i]   (IC % 16 == 0)\n// rows_dyn != 0: row tiles at or past dyn.b * rows_dyn valid rows exit. flags bit 16: act after scale/shift.\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<f32>;\n@group(0) @binding(1) var<storage, read> Wt: array<f32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> Xs: array<array<f32, 64>, 16>;\nvar<workgroup> Ws: array<array<f32, 64>, 16>;\n\n@compute @workgroup_size(16, 16)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_id) l3: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let o0 = wid.x * 64u;\n  let t0 = wid.y * 64u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  let tx = l3.x;\n  let ty = l3.y;\n  var acc: array<array<f32, 4>, 4>;\n  for (var a = 0u; a < 4u; a++) { for (var b = 0u; b < 4u; b++) { acc[a][b] = 0.0; } }\n  let RR = p.K * p.IC;\n  let xt = lid >> 2u;\n  let xr = (lid & 3u) * 4u;\n  let wo = lid >> 3u;\n  let wr = (lid & 7u) * 2u;\n  for (var r0 = 0u; r0 < RR; r0 += 16u) {\n    let k = r0 / p.IC;\n    let i0 = r0 - k * p.IC;\n    let t = t0 + xt;\n    if (t < p.T) {\n      let base = p.x_off + (t + k * p.d) * p.x_stride + i0 + xr;\n      Xs[xr][xt] = X[base];\n      Xs[xr + 1u][xt] = X[base + 1u];\n      Xs[xr + 2u][xt] = X[base + 2u];\n      Xs[xr + 3u][xt] = X[base + 3u];\n    } else {\n      Xs[xr][xt] = 0.0; Xs[xr + 1u][xt] = 0.0; Xs[xr + 2u][xt] = 0.0; Xs[xr + 3u][xt] = 0.0;\n    }\n    for (var h = 0u; h < 2u; h++) {\n      let oo = wo + h * 32u;\n      let o = o0 + oo;\n      var v = vec2f(0.0);\n      if (o < p.O) {\n        let wi = (k * p.O + o) * p.IC + i0 + wr;\n        v = vec2f(Wt[wi], Wt[wi + 1u]);\n      }\n      Ws[wr][oo] = v.x;\n      Ws[wr + 1u][oo] = v.y;\n    }\n    workgroupBarrier();\n    for (var r = 0u; r < 16u; r++) {\n      let x0 = Xs[r][ty]; let x1 = Xs[r][ty + 16u]; let x2 = Xs[r][ty + 32u]; let x3 = Xs[r][ty + 48u];\n      let w0 = Ws[r][tx]; let w1 = Ws[r][tx + 16u]; let w2 = Ws[r][tx + 32u]; let w3 = Ws[r][tx + 48u];\n      acc[0][0] += x0 * w0; acc[0][1] += x0 * w1; acc[0][2] += x0 * w2; acc[0][3] += x0 * w3;\n      acc[1][0] += x1 * w0; acc[1][1] += x1 * w1; acc[1][2] += x1 * w2; acc[1][3] += x1 * w3;\n      acc[2][0] += x2 * w0; acc[2][1] += x2 * w1; acc[2][2] += x2 * w2; acc[2][3] += x2 * w3;\n      acc[3][0] += x3 * w0; acc[3][1] += x3 * w1; acc[3][2] += x3 * w2; acc[3][3] += x3 * w3;\n    }\n    workgroupBarrier();\n  }\n  for (var a = 0u; a < 4u; a++) {\n    let t = t0 + ty + 16u * a;\n    if (t >= p.T) { continue; }\n    for (var b = 0u; b < 4u; b++) {\n      let o = o0 + tx + 16u * b;\n      if (o >= p.O) { continue; }\n      var y = acc[a][b];\n      if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n      let late = (p.flags & 16u) != 0u;\n      if (!late) { y = act(y, p.act, p.cap); }\n      if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n      if ((p.flags & 4u) != 0u) { y += shf[o]; }\n      if (late) { y = act(y, p.act, p.cap); }\n      y *= p.alpha;\n      if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n      Y[p.y_off + t * p.y_stride + o] = y;\n    }\n  }\n}\n", "./kernels/fa_rope.wgsl": "// FuseAlign / Dia RoPE, in place on the q and k parts of a fused qkv buffer (rows of `stride` floats; q at q_off, k at\n// k_off, each [nh][hd]). rotate_half: (x1, x2) -> (x1 c - x2 s, x2 c + x1 s) with per-row tables cs/sn [n][hd / 2]\n// (cos/sin of position * inv_freq; both halves share them).\nstruct P { n: u32, nh: u32, hd: u32, stride: u32, q_off: u32, k_off: u32 }\n@group(0) @binding(0) var<storage, read_write> qkv: array<f32>;\n@group(0) @binding(1) var<storage, read> cs: array<f32>;\n@group(0) @binding(2) var<storage, read> sn: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let hh = p.hd / 2u;\n  let per_row = p.nh * hh;\n  let id = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (id >= p.n * per_row) { return; }\n  let row = id / per_row;\n  let rem = id - row * per_row;\n  let h = rem / hh;\n  let i = rem - h * hh;\n  let c = cs[row * hh + i];\n  let s = sn[row * hh + i];\n  for (var part = 0u; part < 2u; part++) {\n    let base = row * p.stride + select(p.q_off, p.k_off, part == 1u) + h * p.hd + i;\n    let x1 = qkv[base];\n    let x2 = qkv[base + hh];\n    qkv[base] = x1 * c - x2 * s;\n    qkv[base + hh] = x2 * c + x1 * s;\n  }\n}\n", "./kernels/moe_up_lora.wgsl": "// moe_up.wgsl plus the speech-edit adapter's expert shifts on the gate/up pre-activations:\n// hbuf[t][j][f] = silu(Wg[e] . z_t + Ug[e][f] . tl[t][j][0..16)) * (Wu[e] . z_t + Uu[e][f] . tl[t][j][16..32)),\n// e = sel[t][j]; tl = the stacked down-projections (moe_lora_t, R = 32: gate rows then up rows), read from hbuf at\n// float tl_off (past the n x 2 x 1536 outputs: eight storage bindings at most); U f16 [64][2][1536][16] (gate, up).\n// Lane l of a row adds f16 pair l of each factor row.\nstruct P { tl_off: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> sel: array<u32>;\n@group(0) @binding(2) var<storage, read> gq: array<u32>;\n@group(0) @binding(3) var<storage, read> gs: array<f32>;\n@group(0) @binding(4) var<storage, read> uq: array<u32>;\n@group(0) @binding(5) var<storage, read> us: array<f32>;\n@group(0) @binding(6) var<storage, read_write> hbuf: array<f32>;\n@group(0) @binding(7) var<storage, read> U: array<u32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> xs: array<f32, 256>;\nvar<workgroup> rg: array<f32, 256>;\nvar<workgroup> ru: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.z;\n  let j = wid.y;\n  xs[lid] = x[t * 256u + lid];\n  workgroupBarrier();\n  let e = sel[t * 2u + j];\n  let r = wid.x * 32u + (lid >> 3u);\n  let lane = lid & 7u;\n  let row = e * 1536u + r;\n  let qb = row * 32u + lane * 4u;\n  var sg = 0.0;\n  var su = 0.0;\n  for (var w = 0u; w < 4u; w++) {\n    let xl = lane * 32u + w * 4u;\n    let xlo = vec4f(xs[xl], xs[xl + 1u], xs[xl + 2u], xs[xl + 3u]);\n    let xhi = vec4f(xs[xl + 16u], xs[xl + 17u], xs[xl + 18u], xs[xl + 19u]);\n    let g = gq[qb + w]; let u = uq[qb + w];\n    sg += dot(unpack_q4_lo(g), xlo) + dot(unpack_q4_hi(g), xhi);\n    su += dot(unpack_q4_lo(u), xlo) + dot(unpack_q4_hi(u), xhi);\n  }\n  let tb = (t * 2u + j) * 32u + 2u * lane;\n  let fg = unpack2x16float(U[((e * 2u) * 1536u + r) * 8u + lane]);\n  let fu = unpack2x16float(U[((e * 2u + 1u) * 1536u + r) * 8u + lane]);\n  let tg = hbuf[p.tl_off + tb]; let tg1 = hbuf[p.tl_off + tb + 1u];\n  let tu = hbuf[p.tl_off + tb + 16u]; let tu1 = hbuf[p.tl_off + tb + 17u];\n  rg[lid] = sg * gs[row * 8u + lane] + fg.x * tg + fg.y * tg1;\n  ru[lid] = su * us[row * 8u + lane] + fu.x * tu + fu.y * tu1;\n  workgroupBarrier();\n  for (var st = 4u; st > 0u; st >>= 1u) {\n    if (lane < st) { rg[lid] += rg[lid + st]; ru[lid] += ru[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) { hbuf[(t * 2u + j) * 1536u + r] = ru[lid] * silu(rg[lid]); }\n}\n", "./kernels/moe_topk.wgsl": "// Linear-router top-2 of 64 experts, one 64-thread workgroup per token. Selection on lg - rbias (strict >,\n// lowest index wins ties): each thread ranks its expert against all 64 in parallel; ranks 0..1 are picked\n// (native/cl/kernels/moe_topk.cl). Weights = softmax over the two selected raw logits.\n@group(0) @binding(0) var<storage, read> lg: array<f32>;\n@group(0) @binding(1) var<storage, read> rbias: array<f32>;\n@group(0) @binding(2) var<storage, read_write> sel: array<u32>;\n@group(0) @binding(3) var<storage, read_write> wts: array<f32>;\n\nvar<workgroup> lgs: array<f32, 64>;\nvar<workgroup> scs: array<f32, 64>;\nvar<workgroup> picked: array<u32, 2>;\n\n@compute @workgroup_size(64)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) j: u32) {\n  let t = wid.x;\n  let v = lg[t * 64u + j];\n  lgs[j] = v;\n  scs[j] = v - rbias[j];\n  workgroupBarrier();\n  let sj = scs[j];\n  var rank = 0u;\n  for (var e = 0u; e < 64u; e++) {\n    let se = scs[e];\n    rank += select(0u, 1u, se > sj || (se == sj && e < j));\n  }\n  if (rank < 2u) { picked[rank] = j; }\n  workgroupBarrier();\n  if (j == 0u) {\n    let p0 = picked[0];\n    let p1 = picked[1];\n    let l0 = lgs[p0];\n    let l1 = lgs[p1];\n    let mx = max(l0, l1);\n    let e0 = exp(l0 - mx);\n    let e1 = exp(l1 - mx);\n    sel[t * 2u] = p0;\n    sel[t * 2u + 1u] = p1;\n    wts[t * 2u] = e0 / (e0 + e1);\n    wts[t * 2u + 1u] = e1 / (e0 + e1);\n  }\n}\n", "./kernels/gemm_skinny_q8.wgsl": "// gemm_skinny.wgsl with q8_0 weights: int8 W packed 4 per u32 (8 per vec2<u32>), one f32 scale per\n// 32-weight block. Same tile, params and epilogue as gemm_skinny.wgsl; requires IC % 32 == 0.\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<f32>;\n@group(0) @binding(1) var<storage, read> Wq: array<vec2<u32>>;\n@group(0) @binding(7) var<storage, read> Wsc: array<f32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> Xs: array<array<f32, 16>, 32>;   // [r][t]\nvar<workgroup> Ws: array<array<f32, 65>, 32>;   // [r][o], padded\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let o0 = wid.x * 64u;\n  let t0 = wid.y * 16u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  let tx = lid & 15u;\n  let ty = lid >> 4u;\n  var acc: array<f32, 4>;\n  for (var b = 0u; b < 4u; b++) { acc[b] = 0.0; }\n  let RR = p.K * p.IC;\n  for (var r0 = 0u; r0 < RR; r0 += 32u) {\n    let k = r0 / p.IC;\n    let i0 = r0 - k * p.IC;\n    let t = t0 + ty;\n    let xr = tx * 2u;\n    if (t < p.T) {\n      let base = p.x_off + (t + k * p.d) * p.x_stride + i0 + xr;\n      Xs[xr][ty] = X[base];\n      Xs[xr + 1u][ty] = X[base + 1u];\n    } else {\n      Xs[xr][ty] = 0.0;\n      Xs[xr + 1u][ty] = 0.0;\n    }\n    let col = lid >> 2u;\n    let part = (lid & 3u) * 8u;\n    let o = o0 + col;\n    var lo = vec4f(0.0);\n    var hi = vec4f(0.0);\n    if (o < p.O) {\n      let e = (k * p.O + o) * p.IC + i0 + part;\n      let w = Wq[e >> 3u];\n      let s = Wsc[e >> 5u];\n      lo = unpack_i8(w.x) * s;\n      hi = unpack_i8(w.y) * s;\n    }\n    Ws[part][col] = lo.x; Ws[part + 1u][col] = lo.y; Ws[part + 2u][col] = lo.z; Ws[part + 3u][col] = lo.w;\n    Ws[part + 4u][col] = hi.x; Ws[part + 5u][col] = hi.y; Ws[part + 6u][col] = hi.z; Ws[part + 7u][col] = hi.w;\n    workgroupBarrier();\n    for (var r = 0u; r < 32u; r++) {\n      let x = Xs[r][ty];\n      acc[0] += x * Ws[r][tx]; acc[1] += x * Ws[r][tx + 16u];\n      acc[2] += x * Ws[r][tx + 32u]; acc[3] += x * Ws[r][tx + 48u];\n    }\n    workgroupBarrier();\n  }\n  let t = t0 + ty;\n  if (t >= p.T) { return; }\n  for (var b = 0u; b < 4u; b++) {\n    let o = o0 + tx + 16u * b;\n    if (o >= p.O) { continue; }\n    var y = acc[b];\n    if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n    y = act(y, p.act, p.cap);\n    if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n    if ((p.flags & 4u) != 0u) { y += shf[o]; }\n    y *= p.alpha;\n    if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n    Y[p.y_off + t * p.y_stride + o] = y;\n  }\n}\n", "./kernels/gdn_out.wgsl": "// GDN output gate: outp[t][h][d] = rmsnorm_h(o)[d] * nw[d] * silu(z[t][h][d]), eps 1e-5, z = mixed[1536..2048).\n// One 128-thread workgroup per (t, h).\nstruct P { n: u32 }\n@group(0) @binding(0) var<storage, read> o: array<f32>;\n@group(0) @binding(1) var<storage, read> mixed: array<f32>;\n@group(0) @binding(2) var<storage, read> nw: array<f32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<f32, 128>;\n\n@compute @workgroup_size(128)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) d: u32) {\n  let id = wid.x + wid.y * nwg.x;\n  if (id >= p.n * 4u) { return; }\n  let t = id / 4u;\n  let h = id % 4u;\n  let idx = t * 512u + h * 128u + d;\n  let v = o[idx];\n  red[d] = v * v;\n  workgroupBarrier();\n  for (var st = 64u; st > 0u; st >>= 1u) {\n    if (d < st) { red[d] += red[d + st]; }\n    workgroupBarrier();\n  }\n  let rs = inverseSqrt(red[0] / 128.0 + 1e-5);\n  outp[idx] = v * rs * nw[d] * silu(mixed[t * 2056u + 1536u + h * 128u + d]);\n}\n", "./kernels/attention_masked.wgsl": "// Masked probe heads (zonos3-graph.cpp build_probe): decode-row attention of head h over keys 0..dyn.a with the text\n// keys (cache rows text_start + j, j < text_len) outside the head's window [lo, hi] blocked; overwrites the head's row of\n// outp with o * sigmoid(gate). Only heads with flag != 0 of probe layer `layer` (pin layout: probe.wgsl) write.\n// 32 threads per head, online softmax + merge (attention.wgsl).\nstruct P { layer: u32, nh: u32, nkv: u32, hd: u32, ring: u32, scale: f32, gate_off: u32 }\n@group(0) @binding(0) var<storage, read> q: array<f32>;\n@group(0) @binding(1) var<storage, read> kc: array<f32>;\n@group(0) @binding(2) var<storage, read> vc: array<f32>;\n@group(0) @binding(3) var<storage, read> gate: array<f32>;\n@group(0) @binding(4) var<storage, read> pin: array<u32>;\n@group(0) @binding(5) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> qs: array<f32, 64>;\nvar<workgroup> ms: array<f32, 32>;\nvar<workgroup> ls: array<f32, 32>;\nvar<workgroup> accs: array<f32, 2048>;\n\n@compute @workgroup_size(32)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) s: u32) {\n  let h = wid.x;\n  let hd = p.hd;\n  let e = 4u + (p.layer * p.nh + h) * 4u;\n  let ts = i32(pin[0]);\n  let tl = i32(pin[1]);\n  let on = tl != 0 && pin[e + 3u] != 0u;\n  let lo = i32(pin[e + 1u]);\n  let hi = i32(pin[e + 2u]);\n  let nkeys = select(0u, dyn.a + 1u, on);\n  let kvh = h / (p.nh / p.nkv);\n  let qb = h * hd;\n  for (var d = s; d < hd; d += 32u) { qs[d] = q[qb + d]; }\n  workgroupBarrier();\n  var m = -3.0e38;\n  var l = 0.0;\n  var acc: array<f32, 64>;\n  for (var d = 0u; d < hd; d++) { acc[d] = 0.0; }\n  for (var j = s; j < nkeys; j += 32u) {\n    let t = i32(j) - ts;\n    if (t < 0 || t >= tl || (t >= lo && t <= hi)) {\n      let base = ((j % p.ring) * p.nkv + kvh) * hd;\n      var qk = 0.0;\n      for (var d = 0u; d < hd; d++) { qk += qs[d] * kc[base + d]; }\n      let sc = qk * p.scale;\n      let mn = max(m, sc);\n      let corr = exp(m - mn);\n      let pe = exp(sc - mn);\n      l = l * corr + pe;\n      for (var d = 0u; d < hd; d++) { acc[d] = acc[d] * corr + pe * vc[base + d]; }\n      m = mn;\n    }\n  }\n  ms[s] = m;\n  ls[s] = l;\n  for (var d = 0u; d < hd; d++) { accs[s * 64u + d] = acc[d]; }\n  workgroupBarrier();\n  if (!on) { return; }\n  var M = -3.0e38;\n  for (var t = 0u; t < 32u; t++) { M = max(M, ms[t]); }\n  var L = 0.0;\n  for (var t = 0u; t < 32u; t++) { L += ls[t] * exp(ms[t] - M); }\n  let g = sigmoid(gate[p.gate_off + h]);\n  for (var hh = 0u; hh < 2u; hh++) {\n    let d = s + hh * 32u;\n    if (d < hd) {\n      var o = 0.0;\n      for (var t = 0u; t < 32u; t++) { o += accs[t * 64u + d] * exp(ms[t] - M); }\n      outp[qb + d] = o / L * g;\n    }\n  }\n}\n", "./kernels/gdn_conv.wgsl": "// GDN causal depthwise conv (kernel 4) over the raw q|k|v channels of `mixed` with a 3-row history:\n// outp[t][c] = silu(h0*w[c][0] + h1*w[c][1] + h2*w[c][2] + x_t*w[c][3]), tap 0 oldest. One thread per\n// channel walks the rows; hist[c*3 + r] (r = 0 oldest) ends as the last 3 raw rows (exact for n < 3).\nstruct P { n: u32, stride: u32 }\n@group(0) @binding(0) var<storage, read> mixed: array<f32>;\n@group(0) @binding(1) var<storage, read> w: array<f32>;\n@group(0) @binding(2) var<storage, read_write> hist: array<f32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nconst C = 1536u;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let c = wid.x * 256u + lid;\n  if (c >= C) { return; }\n  var h0 = hist[c * 3u];\n  var h1 = hist[c * 3u + 1u];\n  var h2 = hist[c * 3u + 2u];\n  let w0 = w[c * 4u]; let w1 = w[c * 4u + 1u]; let w2 = w[c * 4u + 2u]; let w3 = w[c * 4u + 3u];\n  for (var t = 0u; t < p.n; t++) {\n    let x = mixed[t * p.stride + c];\n    outp[t * C + c] = silu(h0 * w0 + h1 * w1 + h2 * w2 + x * w3);\n    h0 = h1; h1 = h2; h2 = x;\n  }\n  hist[c * 3u] = h0;\n  hist[c * 3u + 1u] = h1;\n  hist[c * 3u + 2u] = h2;\n}\n", "./kernels/add_rmsnorm.wgsl": "// Per row i (input row r = row0 + i): if has_x, res[r] += x[r] (in place);\n// out[i] = res[r] * rsqrt(mean(res[r]^2) + eps) * (has_w ? w : 1).\nstruct P { N: u32, eps: f32, has_x: u32, has_w: u32, row0: u32 }\n@group(0) @binding(0) var<storage, read_write> res: array<f32>;\n@group(0) @binding(1) var<storage, read> x: array<f32>;\n@group(0) @binding(2) var<storage, read> w: array<f32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let i = wid.x;\n  let rb = (p.row0 + i) * p.N;\n  var ss = 0.0;\n  for (var c = lid; c < p.N; c += 256u) {\n    var v = res[rb + c];\n    if (p.has_x != 0u) { v += x[rb + c]; res[rb + c] = v; }\n    ss += v * v;\n  }\n  red[lid] = ss;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  let scale = inverseSqrt(red[0] / f32(p.N) + p.eps);\n  let ob = i * p.N;\n  for (var c = lid; c < p.N; c += 256u) {\n    var v = res[rb + c] * scale;\n    if (p.has_w != 0u) { v *= w[c]; }\n    outp[ob + c] = v;\n  }\n}\n", "./kernels/gconv3x3.wgsl": "// Grouped 3x3 conv, pad 1, channel-last x [T_in][F_in][IC] -> y [T_out][F_out][OC]; w [OC][a][3][3] (kh along F, kw along T):\n// y[t][f][oc] = sum_j (sum_kh sum_kw w[oc][j][kh][kw] * x[t*s_t+kw-1][f*s_f+kh-1][(oc/bg)*a + j]), zero outside.\n// flags: 1 +bias, 2 *scl, 4 +shf, then act.\nstruct P {\n  T_in: u32, F_in: u32, IC: u32, OC: u32, a: u32, bg: u32, s_f: u32, s_t: u32,\n  T_out: u32, F_out: u32, flags: u32, act: u32,\n}\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> w: array<f32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.T_out * p.F_out * p.OC) { return; }\n  let oc = i % p.OC;\n  let r = i / p.OC;\n  let f = r % p.F_out;\n  let t = r / p.F_out;\n  let c0 = (oc / p.bg) * p.a;\n  var s = 0.0;\n  for (var j = 0u; j < p.a; j++) {\n    var term = 0.0;\n    for (var kh = 0u; kh < 3u; kh++) {\n      let fi = i32(f * p.s_f + kh) - 1;\n      if (fi < 0 || fi >= i32(p.F_in)) { continue; }\n      for (var kw = 0u; kw < 3u; kw++) {\n        let ti = i32(t * p.s_t + kw) - 1;\n        if (ti < 0 || ti >= i32(p.T_in)) { continue; }\n        term += w[((oc * p.a + j) * 3u + kh) * 3u + kw] * x[(u32(ti) * p.F_in + u32(fi)) * p.IC + c0 + j];\n      }\n    }\n    s += term;\n  }\n  if ((p.flags & 1u) != 0u) { s += bias[oc]; }\n  if ((p.flags & 2u) != 0u) { s *= scl[oc]; }\n  if ((p.flags & 4u) != 0u) { s += shf[oc]; }\n  y[i] = act(s, p.act, 0.0);\n}\n", "./kernels/steer_add.wgsl": "// Hidden-space steering (zonos3-graph.cpp route): x[x_off + i] += d[d_off + i], i < n, when dyn.b != 0 (per-step gate).\nstruct P { n: u32, x_off: u32, d_off: u32 }\n@group(0) @binding(0) var<storage, read_write> x: array<f32>;\n@group(0) @binding(1) var<storage, read> d: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let i = wid.x * 256u + lid;\n  if (dyn.b == 0u || i >= p.n) { return; }\n  x[p.x_off + i] += d[p.d_off + i];\n}\n", "./kernels/lora_up.wgsl": "// LoRA up-projection added into a linear's output: Y[y_off + r*O + o] += U[o] . t[r*K .. r*K + K), r < n.\n// U f16 [O][K] (K % 8 == 0, K <= 256); t [n][K] = down . x (the adapter's down-projection, gemm / matvec).\nstruct P { O: u32, K: u32, y_off: u32 }\n@group(0) @binding(0) var<storage, read> t: array<f32>;\n@group(0) @binding(1) var<storage, read> U: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> ts: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let r = wid.y;\n  if (lid < p.K) { ts[lid] = t[r * p.K + lid]; }\n  workgroupBarrier();\n  let o = wid.x * 256u + lid;\n  if (o >= p.O) { return; }\n  let k8 = p.K / 8u;\n  var s = 0.0;\n  for (var j = 0u; j < k8; j++) {\n    let w = U[o * k8 + j];\n    let b = j * 8u;\n    s += dot(vec4f(unpack2x16float(w.x), unpack2x16float(w.y)), vec4f(ts[b], ts[b + 1u], ts[b + 2u], ts[b + 3u])) +\n         dot(vec4f(unpack2x16float(w.z), unpack2x16float(w.w)), vec4f(ts[b + 4u], ts[b + 5u], ts[b + 6u], ts[b + 7u]));\n  }\n  Y[p.y_off + r * p.O + o] += s;\n}\n", "./kernels/gemm_q8.wgsl": "// gemm.wgsl with q8_0 weights: int8 W[(k*O + o)*IC + i] packed 4 per u32, one f32 scale per 32-weight\n// block (Wsc[e / 32]). Same tile, params and epilogue as gemm.wgsl; requires IC % 32 == 0.\n// rows_dyn != 0: row tiles at or past dyn.b * rows_dyn valid rows exit.\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<f32>;\n@group(0) @binding(1) var<storage, read> Wq: array<u32>;\n@group(0) @binding(7) var<storage, read> Wsc: array<f32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> Xs: array<array<f32, 64>, 16>;\nvar<workgroup> Ws: array<array<f32, 64>, 16>;\n\n@compute @workgroup_size(16, 16)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_id) l3: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let o0 = wid.x * 64u;\n  let t0 = wid.y * 64u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  let tx = l3.x;\n  let ty = l3.y;\n  var acc: array<array<f32, 4>, 4>;\n  for (var a = 0u; a < 4u; a++) { for (var b = 0u; b < 4u; b++) { acc[a][b] = 0.0; } }\n  let RR = p.K * p.IC;\n  let xt = lid >> 2u;\n  let xr = (lid & 3u) * 4u;\n  let wo = lid >> 2u;\n  let wr = (lid & 3u) * 4u;\n  for (var r0 = 0u; r0 < RR; r0 += 16u) {\n    let k = r0 / p.IC;\n    let i0 = r0 - k * p.IC;\n    let t = t0 + xt;\n    if (t < p.T) {\n      let base = p.x_off + (t + k * p.d) * p.x_stride + i0 + xr;\n      Xs[xr][xt] = X[base];\n      Xs[xr + 1u][xt] = X[base + 1u];\n      Xs[xr + 2u][xt] = X[base + 2u];\n      Xs[xr + 3u][xt] = X[base + 3u];\n    } else {\n      Xs[xr][xt] = 0.0; Xs[xr + 1u][xt] = 0.0; Xs[xr + 2u][xt] = 0.0; Xs[xr + 3u][xt] = 0.0;\n    }\n    let o = o0 + wo;\n    var v = vec4f(0.0);\n    if (o < p.O) {\n      let e = (k * p.O + o) * p.IC + i0 + wr;\n      v = unpack_i8(Wq[e >> 2u]) * Wsc[e >> 5u];\n    }\n    Ws[wr][wo] = v.x; Ws[wr + 1u][wo] = v.y; Ws[wr + 2u][wo] = v.z; Ws[wr + 3u][wo] = v.w;\n    workgroupBarrier();\n    for (var r = 0u; r < 16u; r++) {\n      let x0 = Xs[r][ty]; let x1 = Xs[r][ty + 16u]; let x2 = Xs[r][ty + 32u]; let x3 = Xs[r][ty + 48u];\n      let w0 = Ws[r][tx]; let w1 = Ws[r][tx + 16u]; let w2 = Ws[r][tx + 32u]; let w3 = Ws[r][tx + 48u];\n      acc[0][0] += x0 * w0; acc[0][1] += x0 * w1; acc[0][2] += x0 * w2; acc[0][3] += x0 * w3;\n      acc[1][0] += x1 * w0; acc[1][1] += x1 * w1; acc[1][2] += x1 * w2; acc[1][3] += x1 * w3;\n      acc[2][0] += x2 * w0; acc[2][1] += x2 * w1; acc[2][2] += x2 * w2; acc[2][3] += x2 * w3;\n      acc[3][0] += x3 * w0; acc[3][1] += x3 * w1; acc[3][2] += x3 * w2; acc[3][3] += x3 * w3;\n    }\n    workgroupBarrier();\n  }\n  for (var a = 0u; a < 4u; a++) {\n    let t = t0 + ty + 16u * a;\n    if (t >= p.T) { continue; }\n    for (var b = 0u; b < 4u; b++) {\n      let o = o0 + tx + 16u * b;\n      if (o >= p.O) { continue; }\n      var y = acc[a][b];\n      if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n      y = act(y, p.act, p.cap);\n      if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n      if ((p.flags & 4u) != 0u) { y += shf[o]; }\n      y *= p.alpha;\n      if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n      Y[p.y_off + t * p.y_stride + o] = y;\n    }\n  }\n}\n", "./kernels/attention_win.wgsl": "// Windowed causal self-attention for the codec stages (head dim 64, nkv == nh, no gate) over a ring KV\n// store. One workgroup per (16 query rows, head): K/V tiles of 16 keys are staged in workgroup memory and\n// each row keeps an online softmax. pos = dyn.a * pos_mul + i; tiles starting at or past the\n// dyn.b * pos_mul valid rows exit (padded rows never feed valid rows).\nstruct P { n: u32, nh: u32, window: u32, ring: u32, scale: f32, pos_mul: u32 }\n@group(0) @binding(0) var<storage, read> q: array<f32>;\n@group(0) @binding(1) var<storage, read> kc: array<f32>;\n@group(0) @binding(2) var<storage, read> vc: array<f32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nconst BQ = 16u;\nconst BK = 16u;\nconst HD = 64u;\nvar<workgroup> Qs: array<f32, 1024>;   // [BQ][HD]\nvar<workgroup> Ks: array<f32, 1040>;   // [BK][HD + 1], padded against bank conflicts\nvar<workgroup> Vs: array<f32, 1024>;   // [BK][HD]\nvar<workgroup> Ss: array<f32, 272>;    // [BQ][BK + 1]\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let h = wid.y;\n  let i0 = wid.x * BQ;\n  if (i0 >= dyn.b * p.pos_mul) { return; }\n  let pos0 = dyn.a * p.pos_mul;\n  for (var e = lid; e < BQ * HD; e += 256u) {\n    let i = i0 + e / HD;\n    Qs[e] = select(0.0, q[(i * p.nh + h) * HD + e % HD], i < p.n);\n  }\n  let r = lid >> 4u;      // query row within the tile (scores and outputs)\n  let c = lid & 15u;      // key column within the tile (scores)\n  let od = c * 4u;        // output dims od..od+3\n  let qpos = pos0 + i0 + r;\n  let first = pos0 + i0;\n  let last = first + BQ - 1u;\n  var jlo = 0u;\n  if (first + 1u > p.window) { jlo = first + 1u - p.window; }\n  var o = vec4f(0.0);\n  var m = -3.0e38;\n  var l = 0.0;\n  workgroupBarrier();\n  for (var j0 = jlo; j0 <= last; j0 += BK) {\n    for (var e = lid; e < BK * HD; e += 256u) {\n      let kk = e / HD;\n      let d = e % HD;\n      let slot = (((j0 + kk) % p.ring) * p.nh + h) * HD + d;\n      Ks[kk * (HD + 1u) + d] = kc[slot];\n      Vs[e] = vc[slot];\n    }\n    workgroupBarrier();\n    let j = j0 + c;\n    var s = -3.0e38;\n    if (j <= qpos && qpos - j < p.window) {\n      var acc = 0.0;\n      for (var d = 0u; d < HD; d++) { acc += Qs[r * HD + d] * Ks[c * (HD + 1u) + d]; }\n      s = acc * p.scale;\n    }\n    Ss[r * (BK + 1u) + c] = s;\n    workgroupBarrier();\n    var mt = m;\n    for (var k = 0u; k < BK; k++) { mt = max(mt, Ss[r * (BK + 1u) + k]); }\n    let cr = exp(m - mt);\n    var ls = 0.0;\n    var acc4 = vec4f(0.0);\n    for (var k = 0u; k < BK; k++) {\n      let sv = Ss[r * (BK + 1u) + k];\n      let pe = select(0.0, exp(sv - mt), sv > -1.0e38);\n      ls += pe;\n      acc4 += pe * vec4f(Vs[k * HD + od], Vs[k * HD + od + 1u], Vs[k * HD + od + 2u], Vs[k * HD + od + 3u]);\n    }\n    o = o * cr + acc4;\n    l = l * cr + ls;\n    m = mt;\n    workgroupBarrier();\n  }\n  let i = i0 + r;\n  if (i < p.n) {\n    let ob = (i * p.nh + h) * HD + od;\n    let inv = 1.0 / l;\n    outp[ob] = o.x * inv; outp[ob + 1u] = o.y * inv; outp[ob + 2u] = o.z * inv; outp[ob + 3u] = o.w * inv;\n  }\n}\n", "./kernels/embed.wgsl": "// out[t][c] = sum_{k<11} embd_all[k*V + ids[t*11+k]][c], V = audio vocabulary (4098, 4099 with span-end): the ten audio\n// tables of V rows each, then the text table at row 10*V.\nstruct P { n: u32, V: u32 }\n@group(0) @binding(0) var<storage, read> ids: array<i32>;\n@group(0) @binding(1) var<storage, read> E: array<u32>;\n@group(0) @binding(2) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.y;\n  if (t >= p.n) { return; }\n  let pr = wid.x * 256u + lid;\n  var s = vec2f(0.0);\n  for (var k = 0u; k < 11u; k++) {\n    let row = k * p.V + u32(ids[t * 11u + k]);\n    s += unpack2x16float(E[row * 512u + pr]);\n  }\n  outp[t * 1024u + 2u * pr] = s.x;\n  outp[t * 1024u + 2u * pr + 1u] = s.y;\n}\n", "./kernels/gdn_scan.wgsl": "// Gated delta rule recurrence (ggml_gated_delta_net, scalar gate). State M[h][j][i] (row j = v index)\n// lives in state[(h*128 + j)*128 + i]; one thread owns one row. Per token:\n//   M *= decay;  dl[j] = (v[j] - M[j].k) * beta;  M[j] += dl[j] * k;  o[j] = (M[j].q) / sqrt(128).\n// 64-thread workgroups never straddle a head, so k and q for the token are staged in workgroup memory.\nstruct P { n: u32 }\n@group(0) @binding(0) var<storage, read> qn: array<f32>;\n@group(0) @binding(1) var<storage, read> kn: array<f32>;\n@group(0) @binding(2) var<storage, read> conv: array<f32>;\n@group(0) @binding(3) var<storage, read> decay: array<f32>;\n@group(0) @binding(4) var<storage, read> beta: array<f32>;\n@group(0) @binding(5) var<storage, read_write> state: array<f32>;\n@group(0) @binding(6) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> ks: array<f32, 128>;\nvar<workgroup> qs: array<f32, 128>;\n\n@compute @workgroup_size(64)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let g = wid.x * 64u + lid;\n  let h = g / 128u;\n  let j = g % 128u;\n  let sb = (h * 128u + j) * 128u;\n  var row: array<f32, 128>;\n  for (var i = 0u; i < 128u; i++) { row[i] = state[sb + i]; }\n  for (var t = 0u; t < p.n; t++) {\n    let hb = t * 512u + h * 128u;\n    workgroupBarrier();\n    ks[lid] = kn[hb + lid];\n    ks[lid + 64u] = kn[hb + lid + 64u];\n    qs[lid] = qn[hb + lid];\n    qs[lid + 64u] = qn[hb + lid + 64u];\n    workgroupBarrier();\n    let dc = decay[t * 4u + h];\n    var sk = 0.0;\n    for (var i = 0u; i < 128u; i++) { row[i] *= dc; sk += row[i] * ks[i]; }\n    let dl = (conv[t * 1536u + 1024u + h * 128u + j] - sk) * beta[t * 4u + h];\n    var o = 0.0;\n    for (var i = 0u; i < 128u; i++) { row[i] += dl * ks[i]; o += row[i] * qs[i]; }\n    outp[hb + j] = o * 0.08838834764831845;\n  }\n  for (var i = 0u; i < 128u; i++) { state[sb + i] = row[i]; }\n}\n", "./kernels/gemm_h8.wgsl": "// Register-tiled implicit GEMM over k-major half weights (repack_h8 layout W[K][IC][Op], Op = ceil32(O); one\n// vec4<u32> = 8 halves): adjacent threads (consecutive og) read adjacent half8 chunks; no workgroup memory\n// (native/cl/kernels/gemm_h8.cl GEMM_H8, f32 accumulation). R, LX, LY are module constants injected by Gpu.kernel\n// (name gemm_h8_r<R>_<LX>x<LY>). Thread (og, tg): rows tg*R .. +R-1 x outputs og*8 .. +7.\n// acc[t][o] = sum_k sum_i X[x_off + (min(t,T-1) + k*d)*x_stride + i] * W[k][i][o]; IC % 16 == 0, x_off and x_stride\n// multiples of 4. rows_dyn != 0: row groups at or past dyn.b * rows_dyn valid rows exit. Epilogue as gemm_q8.wgsl.\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<vec4<f32>>;\n@group(0) @binding(1) var<storage, read> W: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nfn lo8(w: vec4<u32>) -> vec4f { return vec4f(unpack2x16float(w.x), unpack2x16float(w.y)); }\nfn hi8(w: vec4<u32>) -> vec4f { return vec4f(unpack2x16float(w.z), unpack2x16float(w.w)); }\n\nfn store1(v: f32, t: u32, o: u32) {\n  if (o >= p.O) { return; }\n  var y = v;\n  if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n  y = act(y, p.act, p.cap);\n  if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n  if ((p.flags & 4u) != 0u) { y += shf[o]; }\n  y *= p.alpha;\n  if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n  Y[p.y_off + t * p.y_stride + o] = y;\n}\n\nfn store8(a: vec4f, b: vec4f, t: u32, o: u32) {\n  store1(a.x, t, o); store1(a.y, t, o + 1u); store1(a.z, t, o + 2u); store1(a.w, t, o + 3u);\n  store1(b.x, t, o + 4u); store1(b.y, t, o + 5u); store1(b.z, t, o + 6u); store1(b.w, t, o + 7u);\n}\n\n@compute @workgroup_size(LX, LY)\nfn main(@builtin(global_invocation_id) gid: vec3u) {\n  let og = gid.x;\n  let t0 = gid.y * R;\n  let OG = (p.O + 7u) / 8u;\n  let OP8 = ((p.O + 31u) / 32u) * 4u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (og >= OG || t0 >= nv) { return; }\n  var acc: array<vec4f, 2u * R>;\n  for (var r = 0u; r < 2u * R; r++) { acc[r] = vec4f(0.0); }\n  var xb: array<u32, R>;\n  for (var k = 0u; k < p.K; k++) {\n    let wb = k * p.IC * OP8 + og;\n    for (var r = 0u; r < R; r++) { xb[r] = (p.x_off + (min(t0 + r, p.T - 1u) + k * p.d) * p.x_stride) >> 2u; }\n    for (var i = 0u; i < p.IC; i += 4u) {\n      let wi = wb + i * OP8;\n      let w0 = W[wi]; let w1 = W[wi + OP8]; let w2 = W[wi + 2u * OP8]; let w3 = W[wi + 3u * OP8];\n      let a0 = lo8(w0); let a1 = lo8(w1); let a2 = lo8(w2); let a3 = lo8(w3);\n      let b0 = hi8(w0); let b1 = hi8(w1); let b2 = hi8(w2); let b3 = hi8(w3);\n      let xi = i >> 2u;\n      for (var r = 0u; r < R; r++) {\n        let xv = X[xb[r] + xi];\n        acc[2u * r] += xv.x * a0 + xv.y * a1 + xv.z * a2 + xv.w * a3;\n        acc[2u * r + 1u] += xv.x * b0 + xv.y * b1 + xv.z * b2 + xv.w * b3;\n      }\n    }\n  }\n  for (var r = 0u; r < R; r++) {\n    let t = t0 + r;\n    if (t < p.T) { store8(acc[2u * r], acc[2u * r + 1u], t, og * 8u); }\n  }\n}\n", "./kernels/upsample_add.wgsl": "// Repeat-upsample along time and add: y[t][k] = e[t / s][k] + xf[t][k], n = T * N.\nstruct P { n: u32, N: u32, s: u32 }\n@group(0) @binding(0) var<storage, read> e: array<f32>;\n@group(0) @binding(1) var<storage, read> xf: array<f32>;\n@group(0) @binding(2) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  let t = i / p.N;\n  y[i] = e[(t / p.s) * p.N + (i - t * p.N)] + xf[i];\n}\n", "./kernels/gemm_h8_ks.wgsl": "// Split-K gemm_h8 for few rows (T <= 32; native/cl/kernels/gemm_h8.cl GEMM_H8_KS, f32 accumulation). S is a module\n// constant injected by Gpu.kernel (name gemm_h8_ks<S>). Workgroup = 8 channel groups (64 outputs) x S K-slices over\n// 4 rows: slice s covers input channels [s*IC/S, (s+1)*IC/S) of every tap (IC % (4*S) == 0); partials reduce in\n// workgroup memory and the 32 (row, output) results of each channel group are finished by the S slice threads.\n// Weights, params, bindings and epilogue as gemm_h8.wgsl.\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<vec4<f32>>;\n@group(0) @binding(1) var<storage, read> W: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\n/** [slice][channel group][row][half] partial sums of 8 outputs (two vec4f per row). */\nvar<workgroup> red: array<vec4f, 8u * S * 4u * 2u>;\n\nfn lo8(w: vec4<u32>) -> vec4f { return vec4f(unpack2x16float(w.x), unpack2x16float(w.y)); }\nfn hi8(w: vec4<u32>) -> vec4f { return vec4f(unpack2x16float(w.z), unpack2x16float(w.w)); }\n\n@compute @workgroup_size(8, S)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_id) l3: vec3u) {\n  let lx = l3.x;\n  let s = l3.y;\n  let og = wid.x * 8u + lx;\n  let t0 = wid.z * 4u;\n  let OG = (p.O + 7u) / 8u;\n  let OP8 = ((p.O + 31u) / 32u) * 4u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  var acc: array<vec4f, 8>;\n  for (var r = 0u; r < 8u; r++) { acc[r] = vec4f(0.0); }\n  if (og < OG) {\n    let len = p.IC / S;\n    let lo = s * len;\n    let hi = lo + len;\n    var xb: array<u32, 4>;\n    for (var k = 0u; k < p.K; k++) {\n      let wb = k * p.IC * OP8 + og;\n      for (var r = 0u; r < 4u; r++) { xb[r] = (p.x_off + (min(t0 + r, p.T - 1u) + k * p.d) * p.x_stride) >> 2u; }\n      for (var i = lo; i < hi; i += 4u) {\n        let wi = wb + i * OP8;\n        let w0 = W[wi]; let w1 = W[wi + OP8]; let w2 = W[wi + 2u * OP8]; let w3 = W[wi + 3u * OP8];\n        let a0 = lo8(w0); let a1 = lo8(w1); let a2 = lo8(w2); let a3 = lo8(w3);\n        let b0 = hi8(w0); let b1 = hi8(w1); let b2 = hi8(w2); let b3 = hi8(w3);\n        let xi = i >> 2u;\n        for (var r = 0u; r < 4u; r++) {\n          let xv = X[xb[r] + xi];\n          acc[2u * r] += xv.x * a0 + xv.y * a1 + xv.z * a2 + xv.w * a3;\n          acc[2u * r + 1u] += xv.x * b0 + xv.y * b1 + xv.z * b2 + xv.w * b3;\n        }\n      }\n    }\n  }\n  let rb = (s * 8u + lx) * 8u;\n  for (var r = 0u; r < 8u; r++) { red[rb + r] = acc[r]; }\n  workgroupBarrier();\n  if (og >= OG) { return; }\n  for (var e = s; e < 32u; e += S) {\n    let r = e >> 3u;\n    let j = e & 7u;\n    let t = t0 + r;\n    let o = og * 8u + j;\n    if (t >= p.T || o >= p.O) { continue; }\n    var y = 0.0;\n    for (var q = 0u; q < S; q++) { y += red[(q * 8u + lx) * 8u + 2u * r + (j >> 2u)][j & 3u]; }\n    if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n    y = act(y, p.act, p.cap);\n    if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n    if ((p.flags & 4u) != 0u) { y += shf[o]; }\n    y *= p.alpha;\n    if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n    Y[p.y_off + t * p.y_stride + o] = y;\n  }\n}\n", "./kernels/patch_down.wgsl": "// Patch down (time-major rows): y[t][ch*h + j] = x[t*h + j][ch]; n = T*C*h outputs, C input channels.\nstruct P { n: u32, C: u32, h: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  let row = p.C * p.h;\n  let t = i / row;\n  let k = i - t * row;\n  let ch = k / p.h;\n  let j = k - ch * p.h;\n  y[i] = x[(t * p.h + j) * p.C + ch];\n}\n", "./kernels/repack_h8.wgsl": "// Repack a q8_0 [K][O][IC] matrix (int8 quants packed 4 per u32, f32 scale per 32-weight block) into the gemm_h8\n// layout: f16 [K][IC][Op], Op = ceil32(O), output channels contiguous per input channel, columns o >= O zero\n// (native/cl/kernels/repack_h8.cl). One thread per output u32 (two adjacent outputs).\nstruct P { O: u32, IC: u32, K: u32, words: u32 }\n@group(0) @binding(0) var<storage, read> Wq: array<u32>;\n@group(0) @binding(1) var<storage, read> Wsc: array<f32>;\n@group(0) @binding(2) var<storage, read_write> outp: array<u32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nfn q8(e: u32) -> f32 {\n  return f32(bitcast<i32>(Wq[e >> 2u] << (24u - 8u * (e & 3u))) >> 24u) * Wsc[e >> 5u];\n}\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.words) { return; }\n  let half_op = ((p.O + 31u) / 32u) * 16u;\n  let o = (i % half_op) * 2u;\n  let r = i / half_op;\n  let ic = r % p.IC;\n  let k = r / p.IC;\n  var v0 = 0.0;\n  var v1 = 0.0;\n  if (o < p.O) { v0 = q8((k * p.O + o) * p.IC + ic); }\n  if (o + 1u < p.O) { v1 = q8((k * p.O + o + 1u) * p.IC + ic); }\n  outp[i] = pack2x16float(vec2f(v0, v1));\n}\n", "./kernels/layernorm.wgsl": "// y = act((x - mean) / sqrt(var + eps) * w + b), biased variance (ggml_norm), one row per workgroup.\n// rows_dyn != 0: rows at or past dyn.b * rows_dyn valid rows exit.\nstruct P { N: u32, eps: f32, act: u32, rows_dyn: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> w: array<f32>;\n@group(0) @binding(2) var<storage, read> b: array<f32>;\n@group(0) @binding(3) var<storage, read_write> y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<f32, 256>;\n\nfn reduce(v: f32, lid: u32) -> f32 {\n  red[lid] = v;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  let r = red[0];\n  workgroupBarrier();\n  return r;\n}\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let row = wid.x + wid.y * nwg.x;\n  if (p.rows_dyn != 0u && row >= dyn.b * p.rows_dyn) { return; }\n  let rb = row * p.N;\n  var s = 0.0;\n  for (var c = lid; c < p.N; c += 256u) { s += x[rb + c]; }\n  let mean = reduce(s, lid) / f32(p.N);\n  var s2 = 0.0;\n  for (var c = lid; c < p.N; c += 256u) { let d = x[rb + c] - mean; s2 += d * d; }\n  let scale = inverseSqrt(reduce(s2, lid) / f32(p.N) + p.eps);\n  for (var c = lid; c < p.N; c += 256u) {\n    y[rb + c] = act((x[rb + c] - mean) * scale * w[c] + b[c], p.act, 0.0);\n  }\n}\n", "./kernels/gemm_bf16.wgsl": "// gemm.wgsl with bf16 weights (two per u32, element 2i in the low half) for the native BF16 autocast recipe\n// (reference encoder + SSL teacher): the X operand is rounded to bf16 as it is loaded (ggml converts src1 to the\n// BF16 vec_dot type), products accumulate in f32, and `rnd` rounds the epilogue to bf16 at the requested points:\n// 1 after the accumulation, 2 after +bias, 4 after act, 8 after *alpha, 16 after +res.\n// Same tile and params as gemm.wgsl (64x64 output tile, 16x16 threads x 4x4 outputs, K-step 16, IC % 16 == 0).\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32, rnd: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<f32>;\n@group(0) @binding(1) var<storage, read> Wt: array<u32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> Xs: array<array<f32, 64>, 16>;\nvar<workgroup> Ws: array<array<f32, 64>, 16>;\n\n@compute @workgroup_size(16, 16)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_id) l3: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let o0 = wid.x * 64u;\n  let t0 = wid.y * 64u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  let tx = l3.x;\n  let ty = l3.y;\n  var acc: array<array<f32, 4>, 4>;\n  for (var a = 0u; a < 4u; a++) { for (var b = 0u; b < 4u; b++) { acc[a][b] = 0.0; } }\n  let RR = p.K * p.IC;\n  let xt = lid >> 2u;\n  let xr = (lid & 3u) * 4u;\n  let wo = lid >> 3u;\n  let wr = (lid & 7u) * 2u;\n  for (var r0 = 0u; r0 < RR; r0 += 16u) {\n    let k = r0 / p.IC;\n    let i0 = r0 - k * p.IC;\n    let t = t0 + xt;\n    if (t < p.T) {\n      let base = p.x_off + (t + k * p.d) * p.x_stride + i0 + xr;\n      Xs[xr][xt] = bf16r(X[base]);\n      Xs[xr + 1u][xt] = bf16r(X[base + 1u]);\n      Xs[xr + 2u][xt] = bf16r(X[base + 2u]);\n      Xs[xr + 3u][xt] = bf16r(X[base + 3u]);\n    } else {\n      Xs[xr][xt] = 0.0; Xs[xr + 1u][xt] = 0.0; Xs[xr + 2u][xt] = 0.0; Xs[xr + 3u][xt] = 0.0;\n    }\n    for (var h = 0u; h < 2u; h++) {\n      let oo = wo + h * 32u;\n      let o = o0 + oo;\n      var v = vec2f(0.0);\n      if (o < p.O) {\n        let w = Wt[((k * p.O + o) * p.IC + i0 + wr) >> 1u];\n        v = vec2f(bitcast<f32>(w << 16u), bitcast<f32>(w & 0xffff0000u));\n      }\n      Ws[wr][oo] = v.x;\n      Ws[wr + 1u][oo] = v.y;\n    }\n    workgroupBarrier();\n    for (var r = 0u; r < 16u; r++) {\n      let x0 = Xs[r][ty]; let x1 = Xs[r][ty + 16u]; let x2 = Xs[r][ty + 32u]; let x3 = Xs[r][ty + 48u];\n      let w0 = Ws[r][tx]; let w1 = Ws[r][tx + 16u]; let w2 = Ws[r][tx + 32u]; let w3 = Ws[r][tx + 48u];\n      acc[0][0] += x0 * w0; acc[0][1] += x0 * w1; acc[0][2] += x0 * w2; acc[0][3] += x0 * w3;\n      acc[1][0] += x1 * w0; acc[1][1] += x1 * w1; acc[1][2] += x1 * w2; acc[1][3] += x1 * w3;\n      acc[2][0] += x2 * w0; acc[2][1] += x2 * w1; acc[2][2] += x2 * w2; acc[2][3] += x2 * w3;\n      acc[3][0] += x3 * w0; acc[3][1] += x3 * w1; acc[3][2] += x3 * w2; acc[3][3] += x3 * w3;\n    }\n    workgroupBarrier();\n  }\n  for (var a = 0u; a < 4u; a++) {\n    let t = t0 + ty + 16u * a;\n    if (t >= p.T) { continue; }\n    for (var b = 0u; b < 4u; b++) {\n      let o = o0 + tx + 16u * b;\n      if (o >= p.O) { continue; }\n      var y = acc[a][b];\n      if ((p.rnd & 1u) != 0u) { y = bf16r(y); }\n      if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n      if ((p.rnd & 2u) != 0u) { y = bf16r(y); }\n      y = act(y, p.act, p.cap);\n      if ((p.rnd & 4u) != 0u) { y = bf16r(y); }\n      if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n      if ((p.flags & 4u) != 0u) { y += shf[o]; }\n      y *= p.alpha;\n      if ((p.rnd & 8u) != 0u) { y = bf16r(y); }\n      if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n      if ((p.rnd & 16u) != 0u) { y = bf16r(y); }\n      Y[p.y_off + t * p.y_stride + o] = y;\n    }\n  }\n}\n", "./kernels/subsample_rows.wgsl": "// Time subsampling of [T][row] rows: y[t][c] = x[t*s][c], n = T_out * row.\nstruct P { n: u32, row: u32, s: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  let t = i / p.row;\n  y[i] = x[t * p.s * p.row + (i - t * p.row)];\n}\n", "./kernels/fa_attention.wgsl": "// Full (non-causal) softmax attention for FuseAlign (head dim 64) and Dia (head dim 128) over n rows of a fused qkv\n// buffer: q, k, v at q_off, k_off, v_off of each `stride`-float row, each [nh][hd]; out rows of out_stride floats.\n// One workgroup per (bq query rows, head). Each row is split over cpr = hd / 16 threads holding 16 query dims and 16\n// output dims in registers; tiles of bk = 512 / hd keys/values are staged in workgroup memory, the score partials\n// reduced through it, and every row keeps an online softmax (F32 throughout).\nstruct P { n: u32, nh: u32, hd: u32, stride: u32, q_off: u32, k_off: u32, v_off: u32, out_stride: u32, scale: f32 }\n@group(0) @binding(0) var<storage, read> qkv: array<f32>;\n@group(0) @binding(1) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nconst DPT = 16u;\nvar<workgroup> Ks: array<f32, 512>;    // [bk][hd]\nvar<workgroup> Vs: array<f32, 512>;    // [bk][hd]\nvar<workgroup> Ps: array<f32, 2048>;   // [bq][cpr][bk] score partials\nvar<workgroup> Ss: array<f32, 512>;    // [bq][bk] scores\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let cpr = p.hd / DPT;\n  let bq = 256u / cpr;\n  let bk = 512u / p.hd;\n  let h = wid.y;\n  let r = lid / cpr;\n  let c = lid - r * cpr;\n  let i = wid.x * bq + r;\n  let valid = i < p.n;\n  var qr: array<f32, 16>;\n  var o: array<f32, 16>;\n  for (var d = 0u; d < DPT; d++) { qr[d] = 0.0; o[d] = 0.0; }\n  if (valid) {\n    let qb = i * p.stride + p.q_off + h * p.hd + c * DPT;\n    for (var d = 0u; d < DPT; d++) { qr[d] = qkv[qb + d]; }\n  }\n  var m = -3.0e38;\n  var l = 0.0;\n  for (var j0 = 0u; j0 < p.n; j0 += bk) {\n    for (var e = lid; e < 512u; e += 256u) {\n      let jj = e / p.hd;\n      let d = e - jj * p.hd;\n      let j = j0 + jj;\n      var kv = 0.0;\n      var vv = 0.0;\n      if (j < p.n) {\n        let base = j * p.stride + h * p.hd + d;\n        kv = qkv[base + p.k_off];\n        vv = qkv[base + p.v_off];\n      }\n      Ks[e] = kv;\n      Vs[e] = vv;\n    }\n    workgroupBarrier();\n    for (var jj = 0u; jj < bk; jj++) {\n      let kb = jj * p.hd + c * DPT;\n      var acc = 0.0;\n      for (var d = 0u; d < DPT; d++) { acc += qr[d] * Ks[kb + d]; }\n      Ps[(r * cpr + c) * bk + jj] = acc;\n    }\n    workgroupBarrier();\n    for (var jj = c; jj < bk; jj += cpr) {\n      var s = 0.0;\n      for (var cc = 0u; cc < cpr; cc++) { s += Ps[(r * cpr + cc) * bk + jj]; }\n      Ss[r * bk + jj] = select(-3.0e38, s * p.scale, j0 + jj < p.n);\n    }\n    workgroupBarrier();\n    var mt = m;\n    for (var jj = 0u; jj < bk; jj++) { mt = max(mt, Ss[r * bk + jj]); }\n    let corr = exp(m - mt);\n    l *= corr;\n    for (var d = 0u; d < DPT; d++) { o[d] *= corr; }\n    for (var jj = 0u; jj < bk; jj++) {\n      let sv = Ss[r * bk + jj];\n      if (sv > -1.0e38) {\n        let pe = exp(sv - mt);\n        l += pe;\n        let vb = jj * p.hd + c * DPT;\n        for (var d = 0u; d < DPT; d++) { o[d] += pe * Vs[vb + d]; }\n      }\n    }\n    m = mt;\n    workgroupBarrier();\n  }\n  if (valid) {\n    let inv = 1.0 / l;\n    let ob = i * p.out_stride + h * p.hd + c * DPT;\n    for (var d = 0u; d < DPT; d++) { outp[ob + d] = o[d] * inv; }\n  }\n}\n", "./kernels/elementwise.wgsl": "// op 0 silu_mul: y = a * silu(b); 1 glu_split: y[r][c] = a[r][c] * sigmoid(a[r][C + c]);\n// op 2 add: y = a + b; 3 snake: y = a + c[ch] * sin2(b[ch] * a)  (b = alpha, c = inv_alpha);\n// op 4 glu_split_bf16: glu_split rounded to bf16 (nn.GLU under BF16 autocast).\nstruct P { op: u32, n: u32, C: u32, a_off: u32, y_off: u32 }\n@group(0) @binding(0) var<storage, read> a: array<f32>;\n@group(0) @binding(1) var<storage, read> b: array<f32>;\n@group(0) @binding(2) var<storage, read> c: array<f32>;\n@group(0) @binding(3) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n// Port of sin2_f32 (zac.cpp): Cody-Waite reduction + Cephes sinf/cosf polynomials.\nfn sin2(v: f32) -> f32 {\n  let q = round(v * 0.63661977236758134);\n  var r = v - q * 1.5703125;\n  r -= q * 4.837512969970703125e-4;\n  r -= q * 7.54978995489188216e-8;\n  let r2 = r * r;\n  let s = r + r * r2 * ((-1.9515295891e-4 * r2 + 8.3321608736e-3) * r2 - 1.6666654611e-1);\n  let cc = 1.0 - 0.5 * r2 + r2 * r2 * ((2.443315711809948e-5 * r2 - 1.388731625493765e-3) * r2 + 4.166664568298827e-2);\n  let t = select(s, cc, (i32(q) & 1) != 0);\n  return t * t;\n}\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  var v = 0.0;\n  switch p.op {\n    case 0u: { v = a[p.a_off + i] * silu(b[i]); }\n    case 1u, 4u: {\n      let r = i / p.C; let ch = i - r * p.C;\n      let base = p.a_off + r * 2u * p.C;\n      v = a[base + ch] * sigmoid(a[base + p.C + ch]);\n      if (p.op == 4u) { v = bf16r(v); }\n    }\n    case 2u: { v = a[p.a_off + i] + b[i]; }\n    default: {\n      let ch = i % p.C;\n      let xv = a[p.a_off + i];\n      v = xv + sin2(b[ch] * xv) * c[ch];\n    }\n  }\n  y[p.y_off + i] = v;\n}\n", "./kernels/moe_down_lora.wgsl": "// moe_down.wgsl plus the speech-edit adapter's expert output shift:\n// out[t][o] = sum_j wts[t][j] * (Wd[e][o] . hbuf[t][j] + Ud[e][o] . td[t][j]), e = sel[t][j]; td [n][2][16] the\n// down-projections of hbuf (moe_lora_t, R = 16), Ud f16 [64][256][16]. Lanes 0..7 of a row add f16 pair `lane`.\n@group(0) @binding(0) var<storage, read> hbuf: array<f32>;\n@group(0) @binding(1) var<storage, read> sel: array<u32>;\n@group(0) @binding(2) var<storage, read> wts: array<f32>;\n@group(0) @binding(3) var<storage, read> dq: array<u32>;\n@group(0) @binding(4) var<storage, read> ds: array<f32>;\n@group(0) @binding(5) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(6) var<storage, read> td: array<f32>;\n@group(0) @binding(7) var<storage, read> U: array<u32>;\n\nvar<workgroup> hs: array<f32, 3072>;\nvar<workgroup> red: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.z;\n  for (var m = 0u; m < 12u; m++) { hs[lid + 256u * m] = hbuf[t * 3072u + lid + 256u * m]; }\n  workgroupBarrier();\n  let r = wid.x * 8u + (lid >> 5u);\n  let lane = lid & 31u;\n  var total = 0.0;\n  for (var j = 0u; j < 2u; j++) {\n    let e = sel[t * 2u + j];\n    let row = e * 256u + r;\n    var s = 0.0;\n    for (var u = lane; u < 192u; u += 32u) {\n      let hb = j * 1536u + (u >> 2u) * 32u + (u & 3u) * 4u;\n      let lo = vec4f(hs[hb], hs[hb + 1u], hs[hb + 2u], hs[hb + 3u]);\n      let hi = vec4f(hs[hb + 16u], hs[hb + 17u], hs[hb + 18u], hs[hb + 19u]);\n      let q = dq[row * 192u + u];\n      s += ds[row * 48u + (u >> 2u)] * (dot(unpack_q4_lo(q), lo) + dot(unpack_q4_hi(q), hi));\n    }\n    if (lane < 8u) {\n      let f = unpack2x16float(U[row * 8u + lane]);\n      let tb = (t * 2u + j) * 16u + 2u * lane;\n      s += f.x * td[tb] + f.y * td[tb + 1u];\n    }\n    red[lid] = s;\n    workgroupBarrier();\n    for (var st = 16u; st > 0u; st >>= 1u) {\n      if (lane < st) { red[lid] += red[lid + st]; }\n      workgroupBarrier();\n    }\n    if (lane == 0u) { total += red[lid] * wts[t * 2u + j]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) { outp[t * 256u + r] = total; }\n}\n", "./kernels/dense_fuse.wgsl": "// Dense stage fusion: acc[t][k] = (S == 0 ? 0 : acc[t][k]) + feat[t][k] * w[S*N + k], n = T * N.\nstruct P { n: u32, N: u32, S: u32 }\n@group(0) @binding(0) var<storage, read> feat: array<f32>;\n@group(0) @binding(1) var<storage, read> w: array<f32>;\n@group(0) @binding(2) var<storage, read_write> acc: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  let v = feat[i] * w[p.S * p.N + i % p.N];\n  acc[i] = select(acc[i] + v, v, p.S == 0u);\n}\n", "./kernels/matvec.wgsl": "// y[y_off + o] = act(W[o] . x[x_off:] + bias[o % nb_bias]) + res[o]; W f16 [O][I] (I % 8 == 0), x_off % 4 == 0.\n// 16 rows per 64-thread workgroup: 4 row-groups x 16 lanes, each row-group computing 4 rows that share every x load\n// (native/cl/kernels/matvec.cl).\nstruct P { O: u32, I: u32, x_off: u32, y_off: u32, nb_bias: u32, flags: u32, act: u32, cap: f32 }\n@group(0) @binding(0) var<storage, read> x: array<vec4<f32>>;\n@group(0) @binding(1) var<storage, read> Wt: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> res: array<f32>;\n@group(0) @binding(4) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<vec4f, 64>;\n\nfn dot8(w: vec4<u32>, xa: vec4f, xb: vec4f) -> f32 {\n  let a = unpack2x16float(w.x); let b = unpack2x16float(w.y);\n  let c = unpack2x16float(w.z); let d = unpack2x16float(w.w);\n  return dot(vec4f(a, b), xa) + dot(vec4f(c, d), xb);\n}\n\n@compute @workgroup_size(64)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let lane = lid & 15u;\n  let rg = lid >> 4u;\n  let o0 = (wid.x + wid.y * nwg.x) * 16u + rg * 4u;\n  let n8 = p.I / 8u;\n  let last = p.O - 1u;\n  let w0 = min(o0, last) * n8;\n  let w1 = min(o0 + 1u, last) * n8;\n  let w2 = min(o0 + 2u, last) * n8;\n  let w3 = min(o0 + 3u, last) * n8;\n  let xb = p.x_off >> 2u;\n  var s = vec4f(0.0);\n  for (var j = lane; j < n8; j += 16u) {\n    let xa = x[xb + 2u * j];\n    let xc = x[xb + 2u * j + 1u];\n    s.x += dot8(Wt[w0 + j], xa, xc);\n    s.y += dot8(Wt[w1 + j], xa, xc);\n    s.z += dot8(Wt[w2 + j], xa, xc);\n    s.w += dot8(Wt[w3 + j], xa, xc);\n  }\n  red[lid] = s;\n  workgroupBarrier();\n  for (var st = 8u; st > 0u; st >>= 1u) {\n    if (lane < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) {\n    let r = red[lid];\n    var v = array<f32, 4>(r.x, r.y, r.z, r.w);\n    for (var k = 0u; k < 4u; k++) {\n      let o = o0 + k;\n      if (o >= p.O) { break; }\n      var t = v[k];\n      if ((p.flags & 1u) != 0u) { t += bias[o % p.nb_bias]; }\n      t = act(t, p.act, p.cap);\n      if ((p.flags & 8u) != 0u) { t += res[o]; }\n      y[p.y_off + o] = t;\n    }\n  }\n}\n", "./kernels/moe_dense_mix.wgsl": "// Dense 4-expert MoE mix (speaker encoder): y[t][k] = newgelu(sum_i softmax(lg[t])[i] * e[t][64i + k]), k < 64.\nstruct P { T: u32 }\n@group(0) @binding(0) var<storage, read> lg: array<f32>;\n@group(0) @binding(1) var<storage, read> e: array<f32>;\n@group(0) @binding(2) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.T * 64u) { return; }\n  let t = i / 64u;\n  let k = i - t * 64u;\n  let l = vec4f(lg[t * 4u], lg[t * 4u + 1u], lg[t * 4u + 2u], lg[t * 4u + 3u]);\n  let m = max(max(l.x, l.y), max(l.z, l.w));\n  let ex = exp(l - vec4f(m));\n  let r = ex * (1.0 / (ex.x + ex.y + ex.z + ex.w));\n  let eb = t * 256u + k;\n  var v = e[eb] * r.x;\n  v += e[eb + 64u] * r.y;\n  v += e[eb + 128u] * r.z;\n  v += e[eb + 192u] * r.w;\n  y[i] = act(v, 6u, 0.0);\n}\n", "./kernels/attention_hd32.wgsl": "// attention.wgsl specialised to head dim 32 (the backbone's): constant-trip loops keep q, the accumulator and the\n// merge in registers. Same params (`hd` is unused) and bindings as attention.wgsl.\nstruct P {\n  n: u32, nh: u32, nkv: u32, pos_dyn: u32, pos0: u32, window: u32, ring: u32, scale: f32,\n  has_gate: u32, gate_stride: u32, gate_off: u32, hd: u32,\n}\n@group(0) @binding(0) var<storage, read> q: array<f32>;\n@group(0) @binding(1) var<storage, read> kc: array<f32>;\n@group(0) @binding(2) var<storage, read> vc: array<f32>;\n@group(0) @binding(3) var<storage, read> gate: array<f32>;\n@group(0) @binding(4) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nconst HD = 32u;\n\nvar<workgroup> qs: array<f32, 32>;\nvar<workgroup> ms: array<f32, 32>;\nvar<workgroup> ls: array<f32, 32>;\nvar<workgroup> accs: array<f32, 1024>;\n\n@compute @workgroup_size(32)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) s: u32) {\n  let id = wid.x + wid.y * nwg.x;\n  if (id >= p.n * p.nh) { return; }\n  let i = id / p.nh;\n  let h = id - i * p.nh;\n  let pos = select(p.pos0, dyn.a, p.pos_dyn != 0u) + i;\n  let kvh = h / (p.nh / p.nkv);\n  let qb = (i * p.nh + h) * HD;\n  for (var d = s; d < HD; d += 32u) { qs[d] = q[qb + d]; }\n  workgroupBarrier();\n  var jlo = 0u;\n  if (pos + 1u > p.window) { jlo = pos + 1u - p.window; }\n  var m = -3.0e38;\n  var l = 0.0;\n  var acc: array<f32, 32>;\n  for (var d = 0u; d < HD; d++) { acc[d] = 0.0; }\n  for (var j = jlo + s; j <= pos; j += 32u) {\n    let base = ((j % p.ring) * p.nkv + kvh) * HD;\n    var qk = 0.0;\n    for (var d = 0u; d < HD; d++) { qk += qs[d] * kc[base + d]; }\n    let sc = qk * p.scale;\n    let mn = max(m, sc);\n    let corr = exp(m - mn);\n    let pe = exp(sc - mn);\n    l = l * corr + pe;\n    for (var d = 0u; d < HD; d++) { acc[d] = acc[d] * corr + pe * vc[base + d]; }\n    m = mn;\n  }\n  ms[s] = m;\n  ls[s] = l;\n  for (var d = 0u; d < HD; d++) { accs[s * HD + d] = acc[d]; }\n  workgroupBarrier();\n  var M = -3.0e38;\n  for (var t = 0u; t < 32u; t++) { M = max(M, ms[t]); }\n  var L = 0.0;\n  for (var t = 0u; t < 32u; t++) { L += ls[t] * exp(ms[t] - M); }\n  var g = 1.0;\n  if (p.has_gate != 0u) { g = sigmoid(gate[p.gate_off + i * p.gate_stride + h]); }\n  for (var d = s; d < HD; d += 32u) {\n    var o = 0.0;\n    for (var t = 0u; t < 32u; t++) { o += accs[t * HD + d] * exp(ms[t] - M); }\n    outp[qb + d] = o / L * g;\n  }\n}\n", "./kernels/gdn_prep.wgsl": "// GDN per-(token, head) prep: q/k l2-normalized as x / sqrt(sum x^2 + 1e-6) (FLA convention);\n// decay = exp(-softplus(a + dt_bias) * exp(A_log)), beta = sigmoid(b). One 128-thread workgroup per (t, h).\nstruct P { n: u32 }\n@group(0) @binding(0) var<storage, read> conv: array<f32>;\n@group(0) @binding(1) var<storage, read> mixed: array<f32>;\n@group(0) @binding(2) var<storage, read> dt_bias: array<f32>;\n@group(0) @binding(3) var<storage, read> a_log: array<f32>;\n@group(0) @binding(4) var<storage, read_write> qn: array<f32>;\n@group(0) @binding(5) var<storage, read_write> kn: array<f32>;\n@group(0) @binding(6) var<storage, read_write> decay: array<f32>;\n@group(0) @binding(7) var<storage, read_write> beta: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<vec2f, 128>;\n\n@compute @workgroup_size(128)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) d: u32) {\n  let id = wid.x + wid.y * nwg.x;\n  if (id >= p.n * 4u) { return; }\n  let t = id / 4u;\n  let h = id % 4u;\n  let q = conv[t * 1536u + h * 128u + d];\n  let k = conv[t * 1536u + 512u + h * 128u + d];\n  red[d] = vec2f(q * q, k * k);\n  workgroupBarrier();\n  for (var st = 64u; st > 0u; st >>= 1u) {\n    if (d < st) { red[d] += red[d + st]; }\n    workgroupBarrier();\n  }\n  let s = red[0];\n  qn[t * 512u + h * 128u + d] = q / sqrt(s.x + 1e-6);\n  kn[t * 512u + h * 128u + d] = k / sqrt(s.y + 1e-6);\n  if (d == 0u) {\n    let a = mixed[t * 2056u + 2048u + h] + dt_bias[h];\n    let b = mixed[t * 2056u + 2052u + h];\n    let sp = select(log(1.0 + exp(a)), a, a > 20.0);\n    decay[t * 4u + h] = exp(-sp * exp(a_log[h]));\n    beta[t * 4u + h] = sigmoid(b);\n  }\n}\n", "./kernels/matvec_q8.wgsl": "// matvec.wgsl with q8_0 weights: int8 W[o][i] (2 vec4<u32> per 32-weight block), f32 scale Wsc[o*I/32 + j];\n// I % 32 == 0, x_off % 4 == 0. y[y_off + o] = act(W[o] . x[x_off:] + bias[o % nb_bias]) + res[o].\n// 16 rows per 64-thread workgroup: 4 row-groups x 16 lanes, each row-group computing 4 rows that share every x load;\n// lane = quant block (native/cl/kernels/matvec_q8.cl).\nstruct P { O: u32, I: u32, x_off: u32, y_off: u32, nb_bias: u32, flags: u32, act: u32, cap: f32 }\n@group(0) @binding(0) var<storage, read> x: array<vec4<f32>>;\n@group(0) @binding(1) var<storage, read> Wq: array<vec4<u32>>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> res: array<f32>;\n@group(0) @binding(4) var<storage, read_write> y: array<f32>;\n@group(0) @binding(7) var<storage, read> Wsc: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<vec4f, 64>;\n\n/** One 32-weight block of row r (quants qa | qb) against x0..x7. */\nfn blk32(qa: vec4<u32>, qb: vec4<u32>, x0: vec4f, x1: vec4f, x2: vec4f, x3: vec4f,\n         x4: vec4f, x5: vec4f, x6: vec4f, x7: vec4f) -> f32 {\n  return dot(unpack_i8(qa.x), x0) + dot(unpack_i8(qa.y), x1) + dot(unpack_i8(qa.z), x2) + dot(unpack_i8(qa.w), x3)\n       + dot(unpack_i8(qb.x), x4) + dot(unpack_i8(qb.y), x5) + dot(unpack_i8(qb.z), x6) + dot(unpack_i8(qb.w), x7);\n}\n\n@compute @workgroup_size(64)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let lane = lid & 15u;\n  let rg = lid >> 4u;\n  let o0 = (wid.x + wid.y * nwg.x) * 16u + rg * 4u;\n  let nb = p.I / 32u;\n  let last = p.O - 1u;\n  let r0 = min(o0, last) * nb;\n  let r1 = min(o0 + 1u, last) * nb;\n  let r2 = min(o0 + 2u, last) * nb;\n  let r3 = min(o0 + 3u, last) * nb;\n  let xb = p.x_off >> 2u;\n  var s = vec4f(0.0);\n  for (var j = lane; j < nb; j += 16u) {\n    let xo = xb + j * 8u;\n    let x0 = x[xo]; let x1 = x[xo + 1u]; let x2 = x[xo + 2u]; let x3 = x[xo + 3u];\n    let x4 = x[xo + 4u]; let x5 = x[xo + 5u]; let x6 = x[xo + 6u]; let x7 = x[xo + 7u];\n    s.x += Wsc[r0 + j] * blk32(Wq[(r0 + j) * 2u], Wq[(r0 + j) * 2u + 1u], x0, x1, x2, x3, x4, x5, x6, x7);\n    s.y += Wsc[r1 + j] * blk32(Wq[(r1 + j) * 2u], Wq[(r1 + j) * 2u + 1u], x0, x1, x2, x3, x4, x5, x6, x7);\n    s.z += Wsc[r2 + j] * blk32(Wq[(r2 + j) * 2u], Wq[(r2 + j) * 2u + 1u], x0, x1, x2, x3, x4, x5, x6, x7);\n    s.w += Wsc[r3 + j] * blk32(Wq[(r3 + j) * 2u], Wq[(r3 + j) * 2u + 1u], x0, x1, x2, x3, x4, x5, x6, x7);\n  }\n  red[lid] = s;\n  workgroupBarrier();\n  for (var st = 8u; st > 0u; st >>= 1u) {\n    if (lane < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) {\n    let r = red[lid];\n    var v = array<f32, 4>(r.x, r.y, r.z, r.w);\n    for (var k = 0u; k < 4u; k++) {\n      let o = o0 + k;\n      if (o >= p.O) { break; }\n      var t = v[k];\n      if ((p.flags & 1u) != 0u) { t += bias[o % p.nb_bias]; }\n      t = act(t, p.act, p.cap);\n      if ((p.flags & 8u) != 0u) { t += res[o]; }\n      y[p.y_off + o] = t;\n    }\n  }\n}\n", "./kernels/embed_edit.wgsl": "// embed.wgsl over the speech-edit vocabulary: the release table E (ten audio tables of V rows, then TV text rows at\n// row 10*V) plus the grown rows X (AX per audio table, then the text marker rows at row 10*AX). Audio id j >= V reads\n// X[k*AX + j - V]; text id j >= TV reads X[10*AX + j - TV].\nstruct P { n: u32, V: u32, AX: u32, TV: u32 }\n@group(0) @binding(0) var<storage, read> ids: array<i32>;\n@group(0) @binding(1) var<storage, read> E: array<u32>;\n@group(0) @binding(2) var<storage, read> X: array<u32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.y;\n  if (t >= p.n) { return; }\n  let pr = wid.x * 256u + lid;\n  var s = vec2f(0.0);\n  for (var k = 0u; k < 11u; k++) {\n    let id = u32(ids[t * 11u + k]);\n    let lim = select(p.V, p.TV, k == 10u);\n    if (id < lim) {\n      s += unpack2x16float(E[(k * p.V + id) * 512u + pr]);\n    } else {\n      s += unpack2x16float(X[(k * p.AX + id - lim) * 512u + pr]);\n    }\n  }\n  outp[t * 1024u + 2u * pr] = s.x;\n  outp[t * 1024u + 2u * pr + 1u] = s.y;\n}\n", "./kernels/attnres.wgsl": "// Full AttnRes route fused with the following weighted RMSNorm. One 256-thread workgroup per output\n// row i (source row r = row0 + i), D <= 1024. Sources s < ns are bank[s] ([ns][n][D]).\n// Logit l_s = q[qi] . rmsnorm(src_s); mix = softmax(l) . src; out[i] = rmsnorm(mix) * w.\nstruct P { D: u32, n: u32, ns: u32, qi: u32, row0: u32, eps: f32 }\n@group(0) @binding(0) var<storage, read> bank: array<f32>;\n@group(0) @binding(1) var<storage, read> q: array<u32>;\n@group(0) @binding(2) var<storage, read> w: array<f32>;\n@group(0) @binding(3) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<vec2f, 256>;\nvar<workgroup> lg: array<f32, 32>;\n\nfn reduce2(lid: u32, v: vec2f) -> vec2f {\n  red[lid] = v;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  let r = red[0];\n  workgroupBarrier();\n  return r;\n}\n\nfn src_at(s: u32, r: u32, c: u32) -> f32 { return bank[(s * p.n + r) * p.D + c]; }\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let i = wid.x;\n  let r = p.row0 + i;\n  let D = p.D;\n  for (var s = 0u; s < p.ns; s++) {\n    var acc = vec2f(0.0);\n    for (var k = 0u; k < 4u; k++) {\n      let c = lid + 256u * k;\n      if (c < D) {\n        let v = src_at(s, r, c);\n        let qp = unpack2x16float(q[(p.qi * D + c) >> 1u]);\n        let qv = select(qp.y, qp.x, (c & 1u) == 0u);\n        acc += vec2f(v * v, qv * v);\n      }\n    }\n    let t = reduce2(lid, acc);\n    if (lid == 0u) { lg[s] = t.y * inverseSqrt(t.x / f32(D) + p.eps); }\n  }\n  workgroupBarrier();\n  var mx = -3.0e38;\n  for (var s = 0u; s < p.ns; s++) { mx = max(mx, lg[s]); }\n  var sum = 0.0;\n  for (var s = 0u; s < p.ns; s++) { sum += exp(lg[s] - mx); }\n  var mixv: array<f32, 4>;\n  for (var k = 0u; k < 4u; k++) { mixv[k] = 0.0; }\n  for (var s = 0u; s < p.ns; s++) {\n    let wt = exp(lg[s] - mx) / sum;\n    for (var k = 0u; k < 4u; k++) {\n      let c = lid + 256u * k;\n      if (c < D) { mixv[k] += wt * src_at(s, r, c); }\n    }\n  }\n  var ss = 0.0;\n  for (var k = 0u; k < 4u; k++) { ss += mixv[k] * mixv[k]; }\n  let scale = inverseSqrt(reduce2(lid, vec2f(ss, 0.0)).x / f32(D) + p.eps);\n  for (var k = 0u; k < 4u; k++) {\n    let c = lid + 256u * k;\n    if (c < D) { outp[i * D + c] = mixv[k] * scale * w[c]; }\n  }\n}\n", "./kernels/patch_up.wgsl": "// Patch up (time-major rows): y[t*h + j][ch] = x[t][ch*h + j]; n = T*h*C outputs, C output channels.\n// rows_dyn != 0: output rows at or past dyn.b * rows_dyn valid rows exit.\nstruct P { n: u32, C: u32, h: u32, rows_dyn: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read_write> y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  let r = i / p.C;\n  if (p.rows_dyn != 0u && r >= dyn.b * p.rows_dyn) { return; }\n  let ch = i % p.C;\n  let t = r / p.h;\n  let j = r % p.h;\n  y[i] = x[t * p.C * p.h + ch * p.h + j];\n}\n", "./kernels/astp_pool.wgsl": "// Attentive statistics pooling over time, one workgroup per column k < N: alpha = softmax_t(att[:, k]),\n// pooled[k] = mean = sum_t alpha*x, pooled[N + k] = sqrt(clamp(sum_t alpha*x*x - mean^2, var_floor, 3e38)).\nstruct P { T: u32, N: u32, var_floor: f32 }\n@group(0) @binding(0) var<storage, read> att: array<f32>;\n@group(0) @binding(1) var<storage, read> x: array<f32>;\n@group(0) @binding(2) var<storage, read_write> pooled: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> red: array<f32, 256>;\nvar<workgroup> red2: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let k = wid.x + wid.y * nwg.x;\n  if (k >= p.N) { return; }\n  var m = -3.0e38;\n  for (var t = lid; t < p.T; t += 256u) { m = max(m, att[t * p.N + k]); }\n  red[lid] = m;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] = max(red[lid], red[lid + st]); }\n    workgroupBarrier();\n  }\n  let M = red[0];\n  workgroupBarrier();\n  var s = 0.0;\n  for (var t = lid; t < p.T; t += 256u) { s += exp(att[t * p.N + k] - M); }\n  red[lid] = s;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  let inv = 1.0 / red[0];\n  workgroupBarrier();\n  var s1 = 0.0;\n  var s2 = 0.0;\n  for (var t = lid; t < p.T; t += 256u) {\n    let a = exp(att[t * p.N + k] - M) * inv;\n    let v = x[t * p.N + k];\n    s1 += a * v;\n    s2 += a * (v * v);\n  }\n  red[lid] = s1;\n  red2[lid] = s2;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] += red[lid + st]; red2[lid] += red2[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lid == 0u) {\n    let mean = red[0];\n    pooled[k] = mean;\n    pooled[p.N + k] = sqrt(clamp(red2[0] - mean * mean, p.var_floor, 3.0e38));\n  }\n}\n", "./kernels/moe_lora_t.wgsl": "// LoRA down-projection of the routed experts: tout[t_off + (t*2 + j)*R + o] = D[e][o] . x[t*x_t + j*x_j ..+I),\n// e = sel[t][j], o < R. D f16 [64][R][I] (R <= 32, I % 2 == 0, I <= 1536). One workgroup per (token, pick): 8 lanes\n// per output row.\nstruct P { R: u32, I: u32, x_t: u32, x_j: u32, t_off: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> sel: array<u32>;\n@group(0) @binding(2) var<storage, read> D: array<u32>;\n@group(0) @binding(3) var<storage, read_write> tout: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> xs: array<f32, 1536>;\nvar<workgroup> red: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.x;\n  let j = wid.y;\n  let x0 = t * p.x_t + j * p.x_j;\n  for (var i = lid; i < p.I; i += 256u) { xs[i] = x[x0 + i]; }\n  workgroupBarrier();\n  let o = lid >> 3u;\n  let lane = lid & 7u;\n  let e = sel[t * 2u + j];\n  var s = 0.0;\n  if (o < p.R) {\n    let i2 = p.I / 2u;\n    let row = (e * p.R + o) * i2;\n    for (var i = lane; i < i2; i += 8u) {\n      let w = unpack2x16float(D[row + i]);\n      s += w.x * xs[2u * i] + w.y * xs[2u * i + 1u];\n    }\n  }\n  red[lid] = s;\n  workgroupBarrier();\n  for (var st = 4u; st > 0u; st >>= 1u) {\n    if (lane < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u && o < p.R) { tout[p.t_off + (t * 2u + j) * p.R + o] = red[lid]; }\n}\n", "./kernels/fa_ew.wgsl": "// FuseAlign elementwise ops over n outputs. op 0 swiglu: y[r][c] = silu(x[r][c]) * x[r][C + c] (x rows of 2C: gate,\n// then up); op 1 bf16: y = x rounded to bf16 (the Dia encoder's bf16 output).\nstruct P { op: u32, n: u32, C: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.n) { return; }\n  if (p.op == 0u) {\n    let r = i / p.C;\n    let c = i - r * p.C;\n    let base = r * 2u * p.C + c;\n    y[i] = silu(x[base]) * x[base + p.C];\n  } else {\n    y[i] = bf16r(x[i]);\n  }\n}\n", "./kernels/fa_argmax.wgsl": "// Per row w of lg [rows][F]: out[out_off + w] = the first index of the row's maximum (torch.argmax), as f32.\n// One workgroup per row.\nstruct P { F: u32, out_off: u32 }\n@group(0) @binding(0) var<storage, read> lg: array<f32>;\n@group(0) @binding(1) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> bv: array<f32, 256>;\nvar<workgroup> bi: array<u32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let w = wid.x;\n  var best = -3.4e38;\n  var idx = 0xffffffffu;\n  for (var f = lid; f < p.F; f += 256u) {\n    let v = lg[w * p.F + f];\n    if (v > best || idx == 0xffffffffu) { best = v; idx = f; }\n  }\n  bv[lid] = best;\n  bi[lid] = idx;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) {\n      let ov = bv[lid + st];\n      let oi = bi[lid + st];\n      if (oi != 0xffffffffu && (bi[lid] == 0xffffffffu || ov > bv[lid] || (ov == bv[lid] && oi < bi[lid]))) {\n        bv[lid] = ov;\n        bi[lid] = oi;\n      }\n    }\n    workgroupBarrier();\n  }\n  if (lid == 0u) { outp[p.out_off + w] = f32(bi[0]); }\n}\n", "./kernels/attention.wgsl": "// Causal/windowed attention over a (ring) KV store; 32 threads per (row, head), online softmax + merge.\n// Head dim hd <= 64. Dynamic mode: pos = dyn.a + i.\nstruct P {\n  n: u32, nh: u32, nkv: u32, pos_dyn: u32, pos0: u32, window: u32, ring: u32, scale: f32,\n  has_gate: u32, gate_stride: u32, gate_off: u32, hd: u32,\n}\n@group(0) @binding(0) var<storage, read> q: array<f32>;\n@group(0) @binding(1) var<storage, read> kc: array<f32>;\n@group(0) @binding(2) var<storage, read> vc: array<f32>;\n@group(0) @binding(3) var<storage, read> gate: array<f32>;\n@group(0) @binding(4) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> qs: array<f32, 64>;\nvar<workgroup> ms: array<f32, 32>;\nvar<workgroup> ls: array<f32, 32>;\nvar<workgroup> accs: array<f32, 2048>;\n\n@compute @workgroup_size(32)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) s: u32) {\n  let id = wid.x + wid.y * nwg.x;\n  if (id >= p.n * p.nh) { return; }\n  let hd = p.hd;\n  let i = id / p.nh;\n  let h = id - i * p.nh;\n  let pos = select(p.pos0, dyn.a, p.pos_dyn != 0u) + i;\n  let kvh = h / (p.nh / p.nkv);\n  let qb = (i * p.nh + h) * hd;\n  for (var d = s; d < hd; d += 32u) { qs[d] = q[qb + d]; }\n  workgroupBarrier();\n  var jlo = 0u;\n  if (pos + 1u > p.window) { jlo = pos + 1u - p.window; }\n  var m = -3.0e38;\n  var l = 0.0;\n  var acc: array<f32, 64>;\n  for (var d = 0u; d < hd; d++) { acc[d] = 0.0; }\n  for (var j = jlo + s; j <= pos; j += 32u) {\n    let base = ((j % p.ring) * p.nkv + kvh) * hd;\n    var qk = 0.0;\n    for (var d = 0u; d < hd; d++) { qk += qs[d] * kc[base + d]; }\n    let sc = qk * p.scale;\n    let mn = max(m, sc);\n    let corr = exp(m - mn);\n    let pe = exp(sc - mn);\n    l = l * corr + pe;\n    for (var d = 0u; d < hd; d++) { acc[d] = acc[d] * corr + pe * vc[base + d]; }\n    m = mn;\n  }\n  ms[s] = m;\n  ls[s] = l;\n  for (var d = 0u; d < hd; d++) { accs[s * 64u + d] = acc[d]; }\n  workgroupBarrier();\n  var M = -3.0e38;\n  for (var t = 0u; t < 32u; t++) { M = max(M, ms[t]); }\n  var L = 0.0;\n  for (var t = 0u; t < 32u; t++) { L += ls[t] * exp(ms[t] - M); }\n  var g = 1.0;\n  if (p.has_gate != 0u) { g = sigmoid(gate[p.gate_off + i * p.gate_stride + h]); }\n  for (var hh = 0u; hh < 2u; hh++) {\n    let d = s + hh * 32u;\n    if (d < hd) {\n      var o = 0.0;\n      for (var t = 0u; t < 32u; t++) { o += accs[t * 64u + d] * exp(ms[t] - M); }\n      outp[qb + d] = o / L * g;\n    }\n  }\n}\n", "./kernels/sample.wgsl": "// Sampler.sample (src/sampler.ts) plus a frame's cold start on the GPU (src/gpu/sampler.ts GpuSampler): one 256-thread\n// workgroup per codebook cb samples logits[cb*V .. +V) (CFG: twin + cfg_scale * (logits - twin)). Order as the host\n// sampler: the audio pad and the special ids other than stop_id masked (stop_id until generated >= min_frames + cb), the\n// stop id's logit raised by stop_bias (LACI's stop boost),\n// repetition penalty on every id among the ring's last rep_window entries, greedy argmax (lowest index on ties),\n// temperature, top-k (ties at the threshold kept), softmax, top-p on the mass before each token (equal probabilities in\n// index order), min-p, then the first kept id in index order whose inclusive prefix mass reaches u[cb] * kept mass\n// (no kept mass: the most probable candidate). Codebooks past the stream row get the audio pad (cold start). Writes\n// ids[cb] (and ids[ncb] = text_pad: the next decode row) and appends the id to the codebook's ring hist[cb][W]\n// (cnt[cb] ids so far). Thread t holds ids [t*C, t*C + C) in registers, C = ceil(V / 256) <= MAXC. Sums run in f32 in\n// GPU order, so draws near a boundary may differ from the host sampler's.\nstruct Smp {\n  V: u32, codebook_size: u32, pad_id: u32, stop_id: u32,\n  min_frames: u32, generated: u32, row: u32, text_pad: u32,\n  greedy: u32, temperature: f32, top_k: u32, top_p: f32,\n  min_p: f32, rep_penalty: f32, rep_window: u32, rep_codebooks: u32,\n  cfg: u32, cfg_scale: f32, W: u32, neg_inf: u32,\n  u: array<vec4<f32>, 3>,\n  stop_bias: f32,\n}\n@group(0) @binding(0) var<storage, read> logits: array<f32>;\n@group(0) @binding(1) var<storage, read> twin: array<f32>;\n@group(0) @binding(2) var<storage, read_write> hist: array<u32>;\n@group(0) @binding(3) var<storage, read_write> cnt: array<u32>;\n@group(0) @binding(4) var<storage, read_write> ids: array<i32>;\n@group(0) @binding(5) var<uniform> smp: Smp;\n\nconst MAXC = 20u;\nconst NONE = 0xffffffffu;\n\nvar<workgroup> redf: array<f32, 256>;\nvar<workgroup> redu: array<u32, 256>;\nvar<workgroup> seen: array<atomic<u32>, 160>;   // repetition penalty bitmap, MAXC * 256 / 32 words\nvar<workgroup> wg_pick: atomic<u32>;\nvar<workgroup> wg_last: atomic<u32>;\n\nstruct Best { v: f32, i: u32 }\n\n// Order-preserving u32 key of a float (NaN-free).\nfn okey(x: f32) -> u32 {\n  let b = bitcast<u32>(x);\n  return select(b | 0x80000000u, ~b, (b >> 31u) == 1u);\n}\nfn ounkey(k: u32) -> f32 { return bitcast<f32>(select(~k, k & 0x7fffffffu, (k >> 31u) == 1u)); }\n\nfn sum_f(lid: u32, v: f32) -> f32 {\n  redf[lid] = v;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { redf[lid] += redf[lid + st]; }\n    workgroupBarrier();\n  }\n  let r = redf[0];\n  workgroupBarrier();\n  return r;\n}\n\nfn max_f(lid: u32, v: f32) -> f32 {\n  redf[lid] = v;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { redf[lid] = max(redf[lid], redf[lid + st]); }\n    workgroupBarrier();\n  }\n  let r = redf[0];\n  workgroupBarrier();\n  return r;\n}\n\nfn sum_u(lid: u32, v: u32) -> u32 {\n  redu[lid] = v;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { redu[lid] += redu[lid + st]; }\n    workgroupBarrier();\n  }\n  let r = redu[0];\n  workgroupBarrier();\n  return r;\n}\n\nfn min_u(lid: u32, v: u32) -> u32 {\n  redu[lid] = v;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { redu[lid] = min(redu[lid], redu[lid + st]); }\n    workgroupBarrier();\n  }\n  let r = redu[0];\n  workgroupBarrier();\n  return r;\n}\n\n// Largest v, lowest i on ties.\nfn best(lid: u32, v: f32, i: u32) -> Best {\n  redf[lid] = v;\n  redu[lid] = i;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) {\n      let ov = redf[lid + st];\n      let oi = redu[lid + st];\n      if (ov > redf[lid] || (ov == redf[lid] && oi < redu[lid])) {\n        redf[lid] = ov;\n        redu[lid] = oi;\n      }\n    }\n    workgroupBarrier();\n  }\n  let r = Best(redf[0], redu[0]);\n  workgroupBarrier();\n  return r;\n}\n\n// Exclusive prefix sum over threads.\nfn scan_u(lid: u32, v: u32) -> u32 {\n  redu[lid] = v;\n  workgroupBarrier();\n  for (var st = 1u; st < 256u; st <<= 1u) {\n    var t = 0u;\n    if (lid >= st) { t = redu[lid - st]; }\n    workgroupBarrier();\n    redu[lid] += t;\n    workgroupBarrier();\n  }\n  var ex = 0u;\n  if (lid > 0u) { ex = redu[lid - 1u]; }\n  workgroupBarrier();\n  return ex;\n}\n\n// Exclusive prefix sum over threads and the total.\nfn scan_f(lid: u32, v: f32) -> vec2<f32> {\n  redf[lid] = v;\n  workgroupBarrier();\n  for (var st = 1u; st < 256u; st <<= 1u) {\n    var t = 0.0;\n    if (lid >= st) { t = redf[lid - st]; }\n    workgroupBarrier();\n    redf[lid] += t;\n    workgroupBarrier();\n  }\n  var ex = 0.0;\n  if (lid > 0u) { ex = redf[lid - 1u]; }\n  let total = redf[255];\n  workgroupBarrier();\n  return vec2<f32>(ex, total);\n}\n\n// Cold start, the next decode row and the repetition ring (one thread per codebook).\nfn emit(cb: u32, ncb: u32, sampled: u32) {\n  var id = sampled;\n  if (cb > smp.row) { id = smp.pad_id; }\n  ids[cb] = i32(id);\n  if (cb == 0u) { ids[ncb] = i32(smp.text_pad); }\n  let c = cnt[cb];\n  hist[cb * smp.W + c % smp.W] = id;\n  cnt[cb] = c + 1u;\n}\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let cb = wid.x;\n  let V = smp.V;\n  let C = (V + 255u) / 256u;\n  let base = lid * C;\n  var n = 0u;\n  if (base < V) { n = min(C, V - base); }\n  let NEG = bitcast<f32>(smp.neg_inf);\n  let off = cb * V;\n  let gate = smp.generated < smp.min_frames + cb;\n  var l: array<f32, MAXC>;\n  for (var j = 0u; j < n; j++) {\n    let i = base + j;\n    var v = logits[off + i];\n    if (smp.cfg != 0u) {\n      let t = twin[off + i];\n      v = t + smp.cfg_scale * (v - t);\n    }\n    if (i >= smp.codebook_size && (i == smp.pad_id || i != smp.stop_id || gate)) { v = NEG; }\n    if (i == smp.stop_id && smp.stop_bias != 0.0 && !gate) { v = v + smp.stop_bias; }\n    l[j] = v;\n  }\n\n  // repetition penalty, once per id among the ring's last rep_window entries\n  let words = (V + 31u) / 32u;\n  for (var w = lid; w < words; w += 256u) { atomicStore(&seen[w], 0u); }\n  if (lid == 0u) {\n    atomicStore(&wg_pick, NONE);\n    atomicStore(&wg_last, 0u);\n  }\n  workgroupBarrier();\n  let penal = smp.rep_penalty != 1.0 && cb < smp.rep_codebooks;\n  if (penal) {\n    let c = cnt[cb];\n    let m = min(c, smp.rep_window);\n    for (var k = lid; k < m; k += 256u) {\n      let t = hist[cb * smp.W + (c - m + k) % smp.W];\n      if (t < smp.codebook_size) { atomicOr(&seen[t >> 5u], 1u << (t & 31u)); }\n    }\n  }\n  workgroupBarrier();\n  if (penal) {\n    for (var j = 0u; j < n; j++) {\n      let i = base + j;\n      if (((atomicLoad(&seen[i >> 5u]) >> (i & 31u)) & 1u) != 0u) {\n        l[j] = select(l[j] * smp.rep_penalty, l[j] / smp.rep_penalty, l[j] > 0.0);\n      }\n    }\n  }\n\n  if (smp.greedy != 0u) {\n    var bv = NEG;\n    var bi = NONE;\n    for (var j = 0u; j < n; j++) {\n      if (bi == NONE || l[j] > bv) { bv = l[j]; bi = base + j; }\n    }\n    let b = best(lid, bv, bi);\n    if (lid == 0u) { emit(cb, nwg.x, b.i); }\n    return;\n  }\n\n  if (smp.temperature > 0.0) {\n    for (var j = 0u; j < n; j++) { l[j] = l[j] / smp.temperature; }\n  }\n\n  // top-k: the k-th largest value (largest key with at least k keys >= it), built bit by bit\n  var kth = NEG;\n  if (smp.top_k > 0u && smp.top_k < V) {\n    var T = 0u;\n    for (var b = 0u; b < 32u; b++) {\n      let probe = T | (0x80000000u >> b);\n      var c = 0u;\n      for (var j = 0u; j < n; j++) { c += select(0u, 1u, okey(l[j]) >= probe); }\n      if (sum_u(lid, c) >= smp.top_k) { T = probe; }\n    }\n    kth = ounkey(T);\n  }\n  var cand = 0u;\n  var mx = NEG;\n  for (var j = 0u; j < n; j++) {\n    if (l[j] >= kth) {\n      cand |= 1u << j;\n      mx = max(mx, l[j]);\n    }\n  }\n\n  // softmax over the candidates; l becomes p (0 outside them)\n  mx = max_f(lid, mx);\n  var e = 0.0;\n  for (var j = 0u; j < n; j++) {\n    var v = 0.0;\n    if (((cand >> j) & 1u) != 0u) { v = exp(l[j] - mx); }\n    l[j] = v;\n    e += v;\n  }\n  let total = sum_f(lid, e);\n  var bv = -1.0;\n  var bi = NONE;\n  for (var j = 0u; j < n; j++) {\n    l[j] = l[j] / total;\n    if (((cand >> j) & 1u) != 0u && l[j] > bv) { bv = l[j]; bi = base + j; }\n  }\n  let top = best(lid, bv, bi);\n\n  var keep = cand;\n  // top-p (a token is dropped when the mass ranked before it exceeds top_p): T = the largest key with mass(p > T) >\n  // top_p; every candidate with p > T is kept except, at the smallest such probability v, the ties (in index order)\n  // ranked past mass(p > v) + rank * v > top_p. Larger levels keep all their ties (their mass is part of mass(p > v)).\n  if (smp.top_p > 0.0 && smp.top_p < 1.0) {\n    let tp = smp.top_p;\n    var T = 0u;\n    for (var b = 0u; b < 32u; b++) {\n      let probe = T | (0x80000000u >> b);\n      var s = 0.0;\n      for (var j = 0u; j < n; j++) { if (bitcast<u32>(l[j]) > probe) { s += l[j]; } }\n      if (sum_f(lid, s) > tp) { T = probe; }\n    }\n    var vmin = NONE;\n    for (var j = 0u; j < n; j++) {\n      let k = bitcast<u32>(l[j]);\n      if (k > T && ((cand >> j) & 1u) != 0u) { vmin = min(vmin, k); }\n    }\n    let vk = min_u(lid, vmin);\n    let vs = bitcast<f32>(vk);\n    var above = 0.0;\n    var ties = 0u;\n    for (var j = 0u; j < n; j++) {\n      let k = bitcast<u32>(l[j]);\n      if (k > vk) { above += l[j]; } else if (k == vk && ((cand >> j) & 1u) != 0u) { ties++; }\n    }\n    let mv = sum_f(lid, above);\n    var rank = scan_u(lid, ties);\n    for (var j = 0u; j < n; j++) {\n      if (((cand >> j) & 1u) == 0u) { continue; }\n      let k = bitcast<u32>(l[j]);\n      if (k == vk) {\n        if (mv + f32(rank) * vs > tp) { keep &= ~(1u << j); }\n        rank++;\n      } else if (k < vk) {\n        keep &= ~(1u << j);\n      }\n    }\n  }\n  if (smp.min_p > 0.0) {\n    let thr = smp.min_p * top.v;\n    for (var j = 0u; j < n; j++) { if (l[j] < thr) { keep &= ~(1u << j); } }\n  }\n\n  // multinomial: the first kept id whose inclusive prefix mass reaches u * (kept mass)\n  var own = 0.0;\n  var lastk = NONE;\n  for (var j = 0u; j < n; j++) {\n    if (((keep >> j) & 1u) != 0u) { own += l[j]; lastk = base + j; }\n  }\n  if (lastk != NONE) { atomicMax(&wg_last, lastk); }\n  let sc = scan_f(lid, own);\n  let r = sc.y * smp.u[cb / 4u][cb % 4u];\n  var acc = sc.x;\n  for (var j = 0u; j < n; j++) {\n    if (((keep >> j) & 1u) == 0u) { continue; }\n    acc += l[j];\n    if (acc >= r) {\n      atomicMin(&wg_pick, base + j);\n      break;\n    }\n  }\n  workgroupBarrier();\n  if (lid == 0u) {\n    var id = top.i;\n    if (sc.y > 0.0) {\n      id = atomicLoad(&wg_pick);\n      if (id == NONE) { id = atomicLoad(&wg_last); }\n    }\n    emit(cb, nwg.x, id);\n  }\n}\n", "./kernels/probe.wgsl": "// Decode-step alignment-probe readout (zonos3-graph.cpp build_probe). pin (u32 words) = [text_start, text_len, 0, 0],\n// then per probe layer l and head h at 4 + (l*nh + h)*4: weight f32, lo, hi, flag (window clipped into [0, text_len)).\n// text_len 0 = probe off.\n// mode 0, one workgroup per head of probe layer `layer`:\n//   sc[layer][h][j] = softmax_{j in [lo, hi]}(q_h . kc[text_start + j][h / (nh/nkv)] * scale), heads with weight != 0.\n// mode 1, one thread per text index j < lmax: acc[j] = sum_l (sum_h w * sc[l][h][j]) over weighted heads with\n//   j in [lo, hi] (0 elsewhere).\nstruct P { mode: u32, layer: u32, nl: u32, nh: u32, nkv: u32, hd: u32, ring: u32, scale: f32, lmax: u32 }\n@group(0) @binding(0) var<storage, read> q: array<f32>;\n@group(0) @binding(1) var<storage, read> kc: array<f32>;\n@group(0) @binding(2) var<storage, read> pin: array<u32>;\n@group(0) @binding(3) var<storage, read_write> sc: array<f32>;\n@group(0) @binding(4) var<storage, read_write> acc: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> qs: array<f32, 64>;\nvar<workgroup> red: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let tl = pin[1];\n  if (p.mode == 1u) {\n    let j = wid.x * 256u + lid;\n    if (tl != 0u && j < p.lmax) {\n      var total = 0.0;\n      for (var l = 0u; l < p.nl; l++) {\n        var s = 0.0;\n        for (var h = 0u; h < p.nh; h++) {\n          let e = 4u + (l * p.nh + h) * 4u;\n          let w = bitcast<f32>(pin[e]);\n          if (w != 0.0 && j >= pin[e + 1u] && j <= pin[e + 2u]) { s += sc[(l * p.nh + h) * p.lmax + j] * w; }\n        }\n        total += s;\n      }\n      acc[j] = total;\n    }\n    return;\n  }\n  let h = wid.x;\n  let e = 4u + (p.layer * p.nh + h) * 4u;\n  let on = tl != 0u && bitcast<f32>(pin[e]) != 0.0;\n  let lo = select(1u, pin[e + 1u], on);\n  let hi = select(0u, pin[e + 2u], on);\n  let kvh = h / (p.nh / p.nkv);\n  if (lid < p.hd) { qs[lid] = q[h * p.hd + lid]; }\n  workgroupBarrier();\n  let ts = pin[0];\n  let base = (p.layer * p.nh + h) * p.lmax;\n  var m = -3.0e38;\n  for (var j = lo + lid; j <= hi; j += 256u) {\n    let kb = (((ts + j) % p.ring) * p.nkv + kvh) * p.hd;\n    var s = 0.0;\n    for (var d = 0u; d < p.hd; d++) { s += qs[d] * kc[kb + d]; }\n    let v = s * p.scale;\n    sc[base + j] = v;\n    m = max(m, v);\n  }\n  red[lid] = m;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] = max(red[lid], red[lid + st]); }\n    workgroupBarrier();\n  }\n  let M = red[0];\n  workgroupBarrier();\n  var sum = 0.0;\n  for (var j = lo + lid; j <= hi; j += 256u) {\n    let ev = exp(sc[base + j] - M);\n    sc[base + j] = ev;\n    sum += ev;\n  }\n  red[lid] = sum;\n  workgroupBarrier();\n  for (var st = 128u; st > 0u; st >>= 1u) {\n    if (lid < st) { red[lid] += red[lid + st]; }\n    workgroupBarrier();\n  }\n  let inv = 1.0 / red[0];\n  for (var j = lo + lid; j <= hi; j += 256u) { sc[base + j] *= inv; }\n}\n", "./kernels/cond_rows.wgsl": "// Conditioning rows (zonos3-graph.cpp build_graph): the summed embedding of the row at absolute position dyn.a + t is\n// replaced by the projected speaker row (pos == speaker_row) or cond_embd.i[bucket_i] (pos == condition_row + i).\n// cond (u32 words): speaker_row i32, condition_row i32, n_cond, bucket[3], 0, 0, then the projected speaker row f32[1024].\n// Tables are f16 [count_i + 1][1024] packed in u32 (the JS side checks bucket_i <= count_i). One thread per column, grid [4, n].\nstruct P { n: u32 }\n@group(0) @binding(0) var<storage, read_write> emb: array<f32>;\n@group(0) @binding(1) var<storage, read> cond: array<u32>;\n@group(0) @binding(2) var<storage, read> t0: array<u32>;\n@group(0) @binding(3) var<storage, read> t1: array<u32>;\n@group(0) @binding(4) var<storage, read> t2: array<u32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.y;\n  if (t >= p.n) { return; }\n  let c = wid.x * 256u + lid;\n  let pos = i32(dyn.a + t);\n  let sr = bitcast<i32>(cond[0]);\n  let cr = bitcast<i32>(cond[1]);\n  let nc = i32(cond[2]);\n  if (sr >= 0 && pos == sr) {\n    emb[t * 1024u + c] = bitcast<f32>(cond[8u + c]);\n    return;\n  }\n  if (cr < 0 || pos < cr || pos >= cr + nc) { return; }\n  let i = u32(pos - cr);\n  let word = cond[3u + i] * 512u + c / 2u;\n  var v: vec2f;\n  if (i == 0u) { v = unpack2x16float(t0[word]); }\n  else if (i == 1u) { v = unpack2x16float(t1[word]); }\n  else { v = unpack2x16float(t2[word]); }\n  emb[t * 1024u + c] = select(v.x, v.y, (c & 1u) != 0u);\n}\n", "./kernels/fa_pool.wgsl": "// FuseAlign word mean pooling: y[w][c] = sum over the word's byte rows j in [spans[2w], spans[2w+1]) of\n// x[(row0 + j) * dim + c] / count (each term scaled, as the pooling matmul does). One workgroup per word.\nstruct P { dim: u32, row0: u32 }\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> spans: array<u32>;\n@group(0) @binding(2) var<storage, read_write> y: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let w = wid.x;\n  let a = spans[2u * w];\n  let b = spans[2u * w + 1u];\n  let inv = 1.0 / f32(max(b - a, 1u));\n  for (var c = lid; c < p.dim; c += 256u) {\n    var s = 0.0;\n    for (var j = a; j < b; j++) { s += x[(p.row0 + j) * p.dim + c] * inv; }\n    y[w * p.dim + c] = s;\n  }\n}\n", "./kernels/edit_logits.wgsl": "// Logits head of the speech-edit vocabulary over the release head: per codebook block cb of VE = V + AX rows,\n// row j < V is the release head's row cb*V + j (base) and row j >= V the grown row cb*AX + j - V (extra); the adapter\n// adds U[r] . t (U f16 [NCB*VE][K], t = down . h), then the softcap: logits[r] = cap * tanh((head + U[r] . t) / cap).\nstruct P { n: u32, V: u32, AX: u32, K: u32, cap: f32 }\n@group(0) @binding(0) var<storage, read> base: array<f32>;\n@group(0) @binding(1) var<storage, read> extra: array<f32>;\n@group(0) @binding(2) var<storage, read> t: array<f32>;\n@group(0) @binding(3) var<storage, read> U: array<vec4<u32>>;\n@group(0) @binding(4) var<storage, read_write> outp: array<f32>;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> ts: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  if (lid < p.K) { ts[lid] = t[lid]; }\n  workgroupBarrier();\n  let r = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (r >= p.n) { return; }\n  let ve = p.V + p.AX;\n  let cb = r / ve;\n  let j = r - cb * ve;\n  var s = 0.0;\n  if (j < p.V) { s = base[cb * p.V + j]; } else { s = extra[cb * p.AX + j - p.V]; }\n  let k8 = p.K / 8u;\n  for (var i = 0u; i < k8; i++) {\n    let w = U[r * k8 + i];\n    let b = i * 8u;\n    s += dot(vec4f(unpack2x16float(w.x), unpack2x16float(w.y)), vec4f(ts[b], ts[b + 1u], ts[b + 2u], ts[b + 3u])) +\n         dot(vec4f(unpack2x16float(w.z), unpack2x16float(w.w)), vec4f(ts[b + 4u], ts[b + 5u], ts[b + 6u], ts[b + 7u]));\n  }\n  outp[r] = act(s, 5u, p.cap);\n}\n", "./kernels/moe_up.wgsl": "// hbuf[t][j][f] = silu(Wg[e] . z_t) * (Wu[e] . z_t), e = sel[t][j]; q4_0 weights [64][1536][256] (4 u32 per block, ggml nibble order).\n// Workgroup = 32 rows x 8 lanes; lane l handles quant block l (32 nibbles = 4 u32) of the row.\n@group(0) @binding(0) var<storage, read> x: array<f32>;\n@group(0) @binding(1) var<storage, read> sel: array<u32>;\n@group(0) @binding(2) var<storage, read> gq: array<u32>;\n@group(0) @binding(3) var<storage, read> gs: array<f32>;\n@group(0) @binding(4) var<storage, read> uq: array<u32>;\n@group(0) @binding(5) var<storage, read> us: array<f32>;\n@group(0) @binding(6) var<storage, read_write> hbuf: array<f32>;\n\nvar<workgroup> xs: array<f32, 256>;\nvar<workgroup> rg: array<f32, 256>;\nvar<workgroup> ru: array<f32, 256>;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_index) lid: u32) {\n  let t = wid.z;\n  let j = wid.y;\n  xs[lid] = x[t * 256u + lid];\n  workgroupBarrier();\n  let e = sel[t * 2u + j];\n  let r = wid.x * 32u + (lid >> 3u);\n  let lane = lid & 7u;\n  let row = e * 1536u + r;\n  let qb = row * 32u + lane * 4u;\n  var sg = 0.0;\n  var su = 0.0;\n  for (var w = 0u; w < 4u; w++) {\n    let xl = lane * 32u + w * 4u;\n    let xlo = vec4f(xs[xl], xs[xl + 1u], xs[xl + 2u], xs[xl + 3u]);\n    let xhi = vec4f(xs[xl + 16u], xs[xl + 17u], xs[xl + 18u], xs[xl + 19u]);\n    let g = gq[qb + w]; let u = uq[qb + w];\n    sg += dot(unpack_q4_lo(g), xlo) + dot(unpack_q4_hi(g), xhi);\n    su += dot(unpack_q4_lo(u), xlo) + dot(unpack_q4_hi(u), xhi);\n  }\n  rg[lid] = sg * gs[row * 8u + lane];\n  ru[lid] = su * us[row * 8u + lane];\n  workgroupBarrier();\n  for (var st = 4u; st > 0u; st >>= 1u) {\n    if (lane < st) { rg[lid] += rg[lid + st]; ru[lid] += ru[lid + st]; }\n    workgroupBarrier();\n  }\n  if (lane == 0u) { hbuf[(t * 2u + j) * 1536u + r] = ru[lid] * silu(rg[lid]); }\n}\n", "./kernels/dwconv.wgsl": "// Causal depthwise conv over a history-prefixed input: y[t][c] = act(sum_k w[k][c] * Xf[t + k][c] (+ b[c])).\n// rnd bits round to bf16: 1 each input as loaded, 2 the tap sum (before bias), 4 the output.\n// rows_dyn != 0: rows at or past dyn.b * rows_dyn valid rows exit.\nstruct P { T: u32, C: u32, K: u32, has_bias: u32, act: u32, rnd: u32, rows_dyn: u32 }\n@group(0) @binding(0) var<storage, read> Xf: array<f32>;\n@group(0) @binding(1) var<storage, read> w: array<f32>;\n@group(0) @binding(2) var<storage, read> b: array<f32>;\n@group(0) @binding(3) var<storage, read_write> y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\n@compute @workgroup_size(256)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(num_workgroups) nwg: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let i = (wid.x + wid.y * nwg.x) * 256u + lid;\n  if (i >= p.T * p.C) { return; }\n  let t = i / p.C;\n  if (p.rows_dyn != 0u && t >= dyn.b * p.rows_dyn) { return; }\n  let ch = i - t * p.C;\n  var s = 0.0;\n  let rin = (p.rnd & 1u) != 0u;\n  for (var k = 0u; k < p.K; k++) {\n    let xv = Xf[(t + k) * p.C + ch];\n    s += w[k * p.C + ch] * select(xv, bf16r(xv), rin);\n  }\n  if ((p.rnd & 2u) != 0u) { s = bf16r(s); }\n  if (p.has_bias != 0u) { s += b[ch]; }\n  var o = act(s, p.act, 0.0);\n  if ((p.rnd & 4u) != 0u) { o = bf16r(o); }\n  y[i] = o;\n}\n", "./kernels/gemm.wgsl": "// Implicit-GEMM causal conv / linear: 64x64 output tile, 16x16 threads x 4x4 outputs, K-step 16.\n// acc[t][o] = sum_k sum_i X[x_off + (t + k*d)*x_stride + i] * W[(k*O + o)*IC + i]   (IC % 16 == 0)\n// rows_dyn != 0: row tiles at or past dyn.b * rows_dyn valid rows exit.\nstruct P {\n  T: u32, O: u32, IC: u32, K: u32, d: u32,\n  x_stride: u32, x_off: u32, y_stride: u32, y_off: u32, r_stride: u32, r_off: u32,\n  nb_bias: u32, flags: u32, act: u32, alpha: f32, cap: f32, rows_dyn: u32,\n}\n@group(0) @binding(0) var<storage, read> X: array<f32>;\n@group(0) @binding(1) var<storage, read> Wt: array<u32>;\n@group(0) @binding(2) var<storage, read> bias: array<f32>;\n@group(0) @binding(3) var<storage, read> scl: array<f32>;\n@group(0) @binding(4) var<storage, read> shf: array<f32>;\n@group(0) @binding(5) var<storage, read> res: array<f32>;\n@group(0) @binding(6) var<storage, read_write> Y: array<f32>;\n@group(0) @binding(14) var<uniform> dyn: Dyn;\n@group(0) @binding(15) var<uniform> p: P;\n\nvar<workgroup> Xs: array<array<f32, 64>, 16>;\nvar<workgroup> Ws: array<array<f32, 64>, 16>;\n\n@compute @workgroup_size(16, 16)\nfn main(@builtin(workgroup_id) wid: vec3u, @builtin(local_invocation_id) l3: vec3u,\n        @builtin(local_invocation_index) lid: u32) {\n  let o0 = wid.x * 64u;\n  let t0 = wid.y * 64u;\n  let nv = select(p.T, min(p.T, dyn.b * p.rows_dyn), p.rows_dyn != 0u);\n  if (t0 >= nv) { return; }\n  let tx = l3.x;\n  let ty = l3.y;\n  var acc: array<array<f32, 4>, 4>;\n  for (var a = 0u; a < 4u; a++) { for (var b = 0u; b < 4u; b++) { acc[a][b] = 0.0; } }\n  let RR = p.K * p.IC;\n  let xt = lid >> 2u;\n  let xr = (lid & 3u) * 4u;\n  let wo = lid >> 3u;\n  let wr = (lid & 7u) * 2u;\n  for (var r0 = 0u; r0 < RR; r0 += 16u) {\n    let k = r0 / p.IC;\n    let i0 = r0 - k * p.IC;\n    let t = t0 + xt;\n    if (t < p.T) {\n      let base = p.x_off + (t + k * p.d) * p.x_stride + i0 + xr;\n      Xs[xr][xt] = X[base];\n      Xs[xr + 1u][xt] = X[base + 1u];\n      Xs[xr + 2u][xt] = X[base + 2u];\n      Xs[xr + 3u][xt] = X[base + 3u];\n    } else {\n      Xs[xr][xt] = 0.0; Xs[xr + 1u][xt] = 0.0; Xs[xr + 2u][xt] = 0.0; Xs[xr + 3u][xt] = 0.0;\n    }\n    for (var h = 0u; h < 2u; h++) {\n      let oo = wo + h * 32u;\n      let o = o0 + oo;\n      var v = vec2f(0.0);\n      if (o < p.O) { v = unpack2x16float(Wt[((k * p.O + o) * p.IC + i0 + wr) >> 1u]); }\n      Ws[wr][oo] = v.x;\n      Ws[wr + 1u][oo] = v.y;\n    }\n    workgroupBarrier();\n    for (var r = 0u; r < 16u; r++) {\n      let x0 = Xs[r][ty]; let x1 = Xs[r][ty + 16u]; let x2 = Xs[r][ty + 32u]; let x3 = Xs[r][ty + 48u];\n      let w0 = Ws[r][tx]; let w1 = Ws[r][tx + 16u]; let w2 = Ws[r][tx + 32u]; let w3 = Ws[r][tx + 48u];\n      acc[0][0] += x0 * w0; acc[0][1] += x0 * w1; acc[0][2] += x0 * w2; acc[0][3] += x0 * w3;\n      acc[1][0] += x1 * w0; acc[1][1] += x1 * w1; acc[1][2] += x1 * w2; acc[1][3] += x1 * w3;\n      acc[2][0] += x2 * w0; acc[2][1] += x2 * w1; acc[2][2] += x2 * w2; acc[2][3] += x2 * w3;\n      acc[3][0] += x3 * w0; acc[3][1] += x3 * w1; acc[3][2] += x3 * w2; acc[3][3] += x3 * w3;\n    }\n    workgroupBarrier();\n  }\n  for (var a = 0u; a < 4u; a++) {\n    let t = t0 + ty + 16u * a;\n    if (t >= p.T) { continue; }\n    for (var b = 0u; b < 4u; b++) {\n      let o = o0 + tx + 16u * b;\n      if (o >= p.O) { continue; }\n      var y = acc[a][b];\n      if ((p.flags & 1u) != 0u) { y += bias[o % p.nb_bias]; }\n      y = act(y, p.act, p.cap);\n      if ((p.flags & 2u) != 0u) { y *= scl[o]; }\n      if ((p.flags & 4u) != 0u) { y += shf[o]; }\n      y *= p.alpha;\n      if ((p.flags & 8u) != 0u) { y += res[p.r_off + t * p.r_stride + o]; }\n      Y[p.y_off + t * p.y_stride + o] = y;\n    }\n  }\n}\n" };
var STORAGE = GPUBufferUsage.STORAGE | GPUBufferUsage.COPY_SRC | GPUBufferUsage.COPY_DST;
async function initGpu(onLost) {
  if (typeof navigator === "undefined" || !navigator.gpu) throw new Error("WebGPU is not available in this browser");
  const adapter = await navigator.gpu.requestAdapter({ powerPreference: "high-performance" });
  if (!adapter) throw new Error("No WebGPU adapter found");
  const device = await adapter.requestDevice({
    requiredLimits: {
      maxStorageBufferBindingSize: adapter.limits.maxStorageBufferBindingSize,
      maxBufferSize: adapter.limits.maxBufferSize
    }
  });
  device.lost.then((info) => {
    if (info.reason !== "destroyed") onLost?.("GPU device lost: " + info.message + "; reload the page");
  });
  device.addEventListener("uncapturederror", (e) => console.error("WebGPU error:", e.error.message));
  return device;
}
var H8_ROWS = /^gemm_h8_r(\d+)_(\d+)x(\d+)$/;
var H8_KS = /^gemm_h8_ks(\d+)$/;
function kernelTemplate(name) {
  let m = H8_ROWS.exec(name);
  if (m) return { base: "gemm_h8", header: `const R = ${m[1]}u;
const LX = ${m[2]}u;
const LY = ${m[3]}u;
` };
  m = H8_KS.exec(name);
  if (m) return { base: "gemm_h8_ks", header: `const S = ${m[1]}u;
` };
  return { base: name, header: "" };
}
var Gpu = class {
  constructor(device) {
    this.device = device;
  }
  kernels = /* @__PURE__ */ new Map();
  dummies = /* @__PURE__ */ new Map();
  staging = /* @__PURE__ */ new Map();
  kernel(name) {
    let k = this.kernels.get(name);
    if (k) return k;
    const { base, header } = kernelTemplate(name);
    const src = kernelSources[`./kernels/${base}.wgsl`];
    if (src === void 0) throw new Error(`unknown kernel ${name}`);
    const code = common_default + "\n" + header + src;
    const module = this.device.createShaderModule({ code, label: name });
    const pipeline = this.device.createComputePipeline({ layout: "auto", compute: { module, entryPoint: "main" }, label: name });
    const bindings = [];
    for (const m of src.matchAll(/@binding\((\d+)\)\s+var(<[^>]+>)?\s+(\w+)/g)) {
      const q = m[2] ?? "";
      bindings.push({ binding: Number(m[1]), name: m[3], writable: q.includes("read_write"), uniform: q.includes("uniform") });
    }
    const fields = [];
    const sm = /struct P\s*\{([^}]*)\}/.exec(src);
    if (sm) for (const f of sm[1].matchAll(/(\w+)\s*:\s*(u32|f32|i32)/g)) fields.push({ name: f[1], type: f[2] });
    k = { name, pipeline, bindings, fields };
    this.kernels.set(name, k);
    return k;
  }
  /** Never-written 256-byte buffer for an unused optional binding slot (one per slot index). */
  dummy(slot) {
    let b = this.dummies.get(slot);
    if (!b) {
      b = this.device.createBuffer({ size: 256, usage: STORAGE, label: `dummy${slot}` });
      this.dummies.set(slot, b);
    }
    return b;
  }
  dummyU = null;
  /** Zero uniform for kernels whose `dyn` block is unused in a given dispatch. */
  dummyUniform() {
    if (!this.dummyU) this.dummyU = this.uniform(16, "dyn0");
    return this.dummyU;
  }
  buffer(bytes, label) {
    return this.device.createBuffer({ size: Math.max(16, Math.ceil(bytes / 16) * 16), usage: STORAGE, label });
  }
  uniform(bytes = 16, label) {
    return this.device.createBuffer({ size: Math.max(16, Math.ceil(bytes / 16) * 16), usage: GPUBufferUsage.UNIFORM | GPUBufferUsage.COPY_DST, label });
  }
  /** queue.writeBuffer for any typed array (sizes rounded up to 4 bytes). */
  write(buf, offset, data) {
    this.device.queue.writeBuffer(buf, offset, data.buffer, data.byteOffset, Math.ceil(data.byteLength / 4) * 4);
  }
  upload(data, label) {
    const b = this.buffer(data.byteLength, label);
    this.write(b, 0, data);
    return b;
  }
  takeStaging(size) {
    const list = this.staging.get(size);
    if (list && list.length) return list.pop();
    return this.device.createBuffer({ size, usage: GPUBufferUsage.MAP_READ | GPUBufferUsage.COPY_DST });
  }
  /**
   * Submit `encodeFn`'s commands, then copy `reads` into staging buffers and return them as Float32Arrays. Every
   * staging buffer maps concurrently; the queue submission happens before the first await.
   */
  async submitRead(encodeFn, reads = []) {
    const enc = this.device.createCommandEncoder();
    encodeFn(enc);
    const st = reads.map((r) => {
      const size = Math.ceil(r.bytes / 4) * 4;
      const s = this.takeStaging(Math.max(16, Math.ceil(size / 16) * 16));
      enc.copyBufferToBuffer(r.buf, r.offset, s, 0, size);
      return s;
    });
    this.device.queue.submit([enc.finish()]);
    if (!st.length) {
      await this.device.queue.onSubmittedWorkDone();
      return [];
    }
    await Promise.all(st.map((s) => s.mapAsync(GPUMapMode.READ)));
    const out = [];
    for (let i = 0; i < st.length; i++) {
      out.push(new Float32Array(st[i].getMappedRange(0, Math.ceil(reads[i].bytes / 4) * 4).slice(0)));
      st[i].unmap();
      const list = this.staging.get(st[i].size) ?? [];
      list.push(st[i]);
      this.staging.set(st[i].size, list);
    }
    return out;
  }
  async read(buf, offset = 0, bytes = buf.size) {
    return (await this.submitRead(() => {
    }, [{ buf, offset, bytes }]))[0];
  }
};

// src/fft.ts
var TWIDDLE_RE = new Float64Array(256);
var TWIDDLE_IM = new Float64Array(256);
for (let i = 0; i < 256; i++) {
  const angle = -2 * Math.acos(-1) * i / 512;
  TWIDDLE_RE[i] = Math.cos(angle);
  TWIDDLE_IM[i] = Math.sin(angle);
}
function fft512(re, im) {
  const n = 512;
  for (let i = 1, j = 0; i < n; i++) {
    let bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) {
      let t = re[i];
      re[i] = re[j];
      re[j] = t;
      t = im[i];
      im[i] = im[j];
      im[j] = t;
    }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const step = n / len, half = len / 2;
    for (let i = 0; i < n; i += len) {
      for (let j = 0; j < half; j++) {
        const wr = TWIDDLE_RE[j * step], wi = TWIDDLE_IM[j * step];
        const a = i + j, b = a + half;
        const vr = re[b] * wr - im[b] * wi, vi = re[b] * wi + im[b] * wr;
        re[b] = re[a] - vr;
        im[b] = im[a] - vi;
        re[a] += vr;
        im[a] += vi;
      }
    }
  }
}

// src/gpu/program.ts
function encodeSteps(enc, steps) {
  let pass = null;
  for (const s of steps) {
    if (s.k === "d") {
      if (!pass) pass = enc.beginComputePass();
      pass.setPipeline(s.pipeline);
      pass.setBindGroup(0, s.bindGroup);
      pass.dispatchWorkgroups(s.wg[0], s.wg[1], s.wg[2]);
      continue;
    }
    if (pass) {
      pass.end();
      pass = null;
    }
    if (s.k === "c") enc.copyBufferToBuffer(s.src, s.srcOff, s.dst, s.dstOff, s.size);
    else if (s.k === "clear") enc.clearBuffer(s.buf, s.off, s.size);
  }
  if (pass) pass.end();
}
var Program = class {
  constructor(steps, owned) {
    this.steps = steps;
    this.owned = owned;
  }
  segments = null;
  encode(enc) {
    encodeSteps(enc, this.steps);
  }
  /** Submits each Builder.split() segment as its own command buffer, so no single submission runs long enough
   *  to trip a GPU driver watchdog (on Linux a reset job surfaces as WebGPU device loss). `prelude` is encoded
   *  before the first segment; `reads` are copied out after the last. */
  run(gpu, reads = [], prelude) {
    if (!this.segments) {
      this.segments = [[]];
      for (const s of this.steps) {
        if (s.k === "split") this.segments.push([]);
        else this.segments[this.segments.length - 1].push(s);
      }
    }
    const segs = this.segments;
    for (let i = 0; i < segs.length - 1; i++) {
      const enc = gpu.device.createCommandEncoder();
      if (i === 0) prelude?.(enc);
      encodeSteps(enc, segs[i]);
      gpu.device.queue.submit([enc.finish()]);
    }
    return gpu.submitRead((enc) => {
      if (segs.length === 1) prelude?.(enc);
      encodeSteps(enc, segs[segs.length - 1]);
    }, reads);
  }
  /** Frees the params uniforms and every scratch buffer allocated through the Builder. */
  destroy() {
    for (const u of this.owned) u.destroy();
    this.owned = [];
  }
};
var MAX_X = 65535;
function linearWg(n) {
  return n <= MAX_X ? [Math.max(1, n), 1, 1] : [MAX_X, Math.ceil(n / MAX_X), 1];
}
var Builder = class {
  constructor(gpu) {
    this.gpu = gpu;
  }
  steps = [];
  uniforms = [];
  dispatch(kernelName, bindings, params, wg) {
    const k = this.gpu.kernel(kernelName);
    const dev = this.gpu.device;
    const entries = [];
    const seenWritable = /* @__PURE__ */ new Set();
    const seenRead = /* @__PURE__ */ new Set();
    for (const b of k.bindings) {
      if (b.name === "p") {
        const data = new ArrayBuffer(Math.max(16, Math.ceil(k.fields.length * 4 / 16) * 16));
        const dv = new DataView(data);
        for (const key of Object.keys(params)) {
          if (!k.fields.some((f) => f.name === key)) throw new Error(`${kernelName}: unknown param ${key}`);
        }
        k.fields.forEach((f, i) => {
          const v = params[f.name] ?? 0;
          if (f.type === "f32") dv.setFloat32(i * 4, v, true);
          else if (f.type === "i32") dv.setInt32(i * 4, v, true);
          else dv.setUint32(i * 4, v >>> 0, true);
        });
        const u = dev.createBuffer({ size: data.byteLength, usage: GPUBufferUsage.UNIFORM, mappedAtCreation: true, label: kernelName + ".p" });
        new Uint8Array(u.getMappedRange()).set(new Uint8Array(data));
        u.unmap();
        this.uniforms.push(u);
        entries.push({ binding: b.binding, resource: { buffer: u } });
        continue;
      }
      let buf = bindings[b.name];
      if (b.uniform) {
        if (!buf) throw new Error(`${kernelName}: missing uniform ${b.name}`);
      } else if (!buf) {
        buf = this.gpu.dummy(b.binding);
      } else {
        if (b.writable ? seenRead.has(buf) || seenWritable.has(buf) : seenWritable.has(buf))
          throw new Error(`${kernelName}: buffer bound twice with a writable alias (${b.name})`);
        (b.writable ? seenWritable : seenRead).add(buf);
      }
      entries.push({ binding: b.binding, resource: { buffer: buf } });
    }
    for (const key of Object.keys(bindings)) {
      if (!k.bindings.some((b) => b.name === key)) throw new Error(`${kernelName}: unknown binding ${key}`);
    }
    const bindGroup = dev.createBindGroup({ layout: k.pipeline.getBindGroupLayout(0), entries, label: kernelName });
    this.steps.push({ k: "d", pipeline: k.pipeline, bindGroup, wg, label: kernelName });
  }
  freeBySize = /* @__PURE__ */ new Map();
  /** Scratch buffer owned (and destroyed) by the resulting Program. */
  buf(bytes, label) {
    const b = this.gpu.buffer(bytes, label);
    this.uniforms.push(b);
    return b;
  }
  /** Scratch buffer that may reuse one handed back via release(); steps run in order, so reuse after
   *  the last recorded reader is safe. */
  tmp(bytes, label) {
    const size = Math.max(16, Math.ceil(bytes / 16) * 16);
    return this.freeBySize.get(size)?.pop() ?? this.buf(size, label);
  }
  release(buf) {
    const list = this.freeBySize.get(buf.size) ?? [];
    list.push(buf);
    this.freeBySize.set(buf.size, list);
  }
  copy(src, srcOff, dst, dstOff, size) {
    if (size > 0) this.steps.push({ k: "c", src, srcOff, dst, dstOff, size });
  }
  clear(buf, off, size) {
    if (size > 0) this.steps.push({ k: "clear", buf, off, size });
  }
  /** Ends a submission segment for Program.run (Program.encode ignores it). */
  split() {
    this.steps.push({ k: "split" });
  }
  finish() {
    const p = new Program(this.steps, this.uniforms);
    this.steps = [];
    this.uniforms = [];
    return p;
  }
};

// src/gpu/ops.ts
var ACT = { none: 0, silu: 1, gelu: 2, relu: 3, tanh: 4, softcap: 5, newgelu: 6 };
var ACT_AFTER_SHIFT = 16;
function layernorm(b, x, w, bias, y, rows, N, eps, act = 0, ex = {}) {
  b.dispatch(
    "layernorm",
    { x, w, b: bias, y, dyn: ex.dyn ?? b.gpu.dummyUniform() },
    { N, eps, act, rows_dyn: ex.rowsDyn ?? 0 },
    linearWg(rows)
  );
}
function dwconv(b, Xf, w, y, T, C, K, bias, act = 0, rnd = 0, ex = {}) {
  b.dispatch(
    "dwconv",
    { Xf, w, b: bias, y, dyn: ex.dyn ?? b.gpu.dummyUniform() },
    { T, C, K, has_bias: bias ? 1 : 0, act, rnd, rows_dyn: ex.rowsDyn ?? 0 },
    linearWg(Math.ceil(T * C / 256))
  );
}
function attention(b, q, kc, vc, out, o, ex = {}) {
  if (o.hd > 64) throw new Error(`attention: hd=${o.hd} > 64`);
  b.dispatch(o.hd === 32 ? "attention_hd32" : "attention", { q, kc, vc, gate: ex.gate, outp: out, dyn: ex.dyn ?? b.gpu.dummyUniform() }, {
    n: o.n,
    nh: o.nh,
    nkv: o.nkv,
    pos_dyn: o.posDyn ? 1 : 0,
    pos0: o.pos0 ?? 0,
    window: o.window,
    ring: o.ring,
    scale: o.scale,
    has_gate: ex.gate ? 1 : 0,
    gate_stride: o.gate_stride ?? 0,
    gate_off: o.gate_off ?? 0,
    hd: o.hd
  }, linearWg(o.n * o.nh));
}
function gemmF32(b, X, W, Y, o, ex = {}) {
  if (o.IC % 16) throw new Error(`gemmF32: IC=${o.IC} must be a multiple of 16`);
  if (W.dtype !== "f32") throw new Error(`gemmF32: unsupported weight dtype ${W.dtype}`);
  if (o.rowsDyn && !ex.dyn) throw new Error("gemmF32: rowsDyn requires ex.dyn");
  const flags = (ex.bias ? 1 : 0) | (ex.scale ? 2 : 0) | (ex.shift ? 4 : 0) | (ex.res ? 8 : 0) | (o.actAfterShift ? ACT_AFTER_SHIFT : 0);
  b.dispatch("gemm_f32", { X, Wt: W.buf, bias: ex.bias, scl: ex.scale, shf: ex.shift, res: ex.res, Y, dyn: ex.dyn ?? b.gpu.dummyUniform() }, {
    T: o.T,
    O: o.O,
    IC: o.IC,
    K: o.K ?? 1,
    d: o.d ?? 1,
    x_stride: o.x_stride ?? o.IC,
    x_off: o.x_off ?? 0,
    y_stride: o.y_stride ?? o.O,
    y_off: o.y_off ?? 0,
    r_stride: o.r_stride ?? o.O,
    r_off: o.r_off ?? 0,
    nb_bias: o.nb_bias ?? o.O,
    flags,
    act: o.act ?? 0,
    alpha: o.alpha ?? 1,
    cap: o.cap ?? 0,
    rows_dyn: o.rowsDyn ?? 0
  }, [Math.ceil(o.O / 64), Math.ceil(o.T / 64), 1]);
}
function gconv3x3(b, x, w, y, o, ex = {}) {
  if (o.IC % o.a || o.OC % (o.IC / o.a)) throw new Error(`gconv3x3: IC=${o.IC} a=${o.a} OC=${o.OC} do not form groups`);
  const T_out = Math.floor((o.T_in - 1) / o.s_t) + 1, F_out = Math.floor((o.F_in - 1) / o.s_f) + 1;
  b.dispatch("gconv3x3", { x, w, bias: ex.bias, scl: ex.scale, shf: ex.shift, y }, {
    T_in: o.T_in,
    F_in: o.F_in,
    IC: o.IC,
    OC: o.OC,
    a: o.a,
    bg: o.OC / (o.IC / o.a),
    s_f: o.s_f,
    s_t: o.s_t,
    T_out,
    F_out,
    flags: (ex.bias ? 1 : 0) | (ex.scale ? 2 : 0) | (ex.shift ? 4 : 0),
    act: o.act ?? 0
  }, linearWg(Math.ceil(T_out * F_out * o.OC / 256)));
  return [T_out, F_out];
}
function subsampleRows(b, x, y, T_out, row, s) {
  const n = T_out * row;
  b.dispatch("subsample_rows", { x, y }, { n, row, s }, linearWg(Math.ceil(n / 256)));
}
function moeDenseMix(b, lg, e, y, T) {
  b.dispatch("moe_dense_mix", { lg, e, y }, { T }, linearWg(Math.ceil(T * 64 / 256)));
}
function upsampleAdd(b, e, xf, y, T, N, s) {
  const n = T * N;
  b.dispatch("upsample_add", { e, xf, y }, { n, N, s }, linearWg(Math.ceil(n / 256)));
}
function denseFuse(b, feat, w, acc, T, N, S) {
  const n = T * N;
  b.dispatch("dense_fuse", { feat, w, acc }, { n, N, S }, linearWg(Math.ceil(n / 256)));
}
function astpPool(b, att, x, pooled, T, N, varFloor) {
  b.dispatch("astp_pool", { att, x, pooled }, { T, N, var_floor: varFloor }, linearWg(N));
}

// src/resample.ts
var Resampler = class {
  // one past the last non-zero tap per row
  constructor(kernel, orig = 736, nw = 735, width = 17) {
    this.kernel = kernel;
    this.orig = orig;
    this.nw = nw;
    this.width = width;
    this.kl = 2 * width + orig;
    if (kernel.length !== nw * this.kl) throw new Error(`resampler: kernel has ${kernel.length} taps, expected ${nw * this.kl}`);
    this.lo = new Int32Array(nw);
    this.hi = new Int32Array(nw);
    for (let i = 0; i < nw; i++) {
      const ki = i * this.kl;
      let a = 0;
      while (a < this.kl && kernel[ki + a] === 0) a++;
      let z = this.kl;
      while (z > a && kernel[ki + z - 1] === 0) z--;
      this.lo[i] = a;
      this.hi[i] = z;
    }
  }
  buf = new Float32Array(0);
  len = 0;
  // valid samples in buf
  base = 0;
  // absolute index of buf[0]
  inCount = 0;
  // total samples pushed
  nextBlock = 0;
  kl;
  lo;
  // first non-zero tap per row
  hi;
  push(x) {
    if (this.len + x.length > this.buf.length) {
      const nb = new Float32Array(Math.max(this.len + x.length, 2 * this.buf.length));
      nb.set(this.buf.subarray(0, this.len));
      this.buf = nb;
    }
    this.buf.set(x, this.len);
    this.len += x.length;
    this.inCount += x.length;
    return this.run(false);
  }
  flush() {
    return this.run(true);
  }
  reset() {
    this.len = 0;
    this.base = 0;
    this.inCount = 0;
    this.nextBlock = 0;
  }
  run(flush) {
    const { orig: O, nw: N, width: W, kl: KL, kernel, lo, hi } = this;
    const total = flush ? Math.floor((N * this.inCount + O - 1) / O) : -1;
    const blocks = [];
    const xw = new Float32Array(KL);
    for (; ; this.nextBlock++) {
      const n = this.nextBlock, x0 = n * O - W;
      if (flush ? n * N >= total : x0 + KL > this.inCount) break;
      for (let k = 0; k < KL; k++) {
        const j = x0 + k;
        xw[k] = j < 0 || j >= this.inCount ? 0 : this.buf[j - this.base];
      }
      const emit = flush ? Math.min(N, total - n * N) : N;
      const y = new Float32Array(emit);
      for (let i = 0; i < emit; i++) {
        const ki = i * KL;
        let acc = 0;
        for (let k = lo[i]; k < hi[i]; k++) acc += kernel[ki + k] * xw[k];
        y[i] = acc;
      }
      blocks.push(y);
    }
    const keepFrom = Math.min(this.inCount, Math.max(0, this.nextBlock * O - W));
    if (keepFrom > this.base) {
      const drop = keepFrom - this.base;
      this.buf.copyWithin(0, drop, this.len);
      this.len -= drop;
      this.base = keepFrom;
    }
    const out = new Float32Array(blocks.reduce((a, b) => a + b.length, 0));
    let o = 0;
    for (const b of blocks) {
      out.set(b, o);
      o += b.length;
    }
    return out;
  }
};

// src/speaker.ts
var HIDDEN = 64;
var FEAT = 2560;
var IN_C = 32;
var N_MELS = 80;
var BINS = 257;
var EMB = 192;
var FRAME_LEN = 400;
var FRAME_SHIFT = 160;
var N_FFT = 512;
var N_HEADS = 4;
var POS_K = 113;
var MAX_SAMPLES_16K = 60 * 16e3;
var MAX_ROW_FLOATS = 10240;
var PROGRAM_CACHE = 4;
var ERROR = "speaker embedding computation failed";
var LAYOUT_ERROR = "spk: tensor layout does not match MECT_B2";
var rep = (n, c) => Array.from({ length: n }, () => c);
var MECT_B2 = [
  rep(2, { cnn: 3, outCh: 32, sF: 1, sT: 1, expansion: 4 }),
  [{ cnn: 3, outCh: 64, sF: 2, sT: 1, expansion: 2 }, ...rep(3, { cnn: 3, outCh: 64, sF: 1, sT: 2, expansion: 2 })],
  [{ cnn: 3, outCh: 128, sF: 2, sT: 1, expansion: 2 }, ...rep(4, { cnn: 3, outCh: 128, sF: 1, sT: 2, expansion: 2 })],
  [{ cnn: 3, outCh: 256, sF: 2, sT: 1, expansion: 1 }, ...rep(2, { cnn: 2, outCh: 256, sF: 1, sT: 2, expansion: 1 })]
];
function checkMeta(meta) {
  const want = {
    "general.architecture": "mect_spk",
    backbone: "MECT_B2",
    sample_rate: 16e3,
    max_seconds: 60,
    embedding_length: EMB,
    n_mels: N_MELS,
    frame_length: FRAME_LEN,
    frame_shift: FRAME_SHIFT,
    n_fft: N_FFT,
    n_heads: N_HEADS,
    n_experts: 4,
    pos_kernel: POS_K
  };
  for (const [k, v] of Object.entries(want))
    if (meta[k] !== v) throw new Error("spk: unsupported or incomplete MECT-B2 speaker encoder metadata");
}
var SpeakerEncoder = class _SpeakerEncoder {
  constructor(gpu, w, head) {
    this.gpu = gpu;
    this.w = w;
    this.head = head;
    const host = (n) => {
      const t = w.host.get(n);
      if (!t) throw new Error(`spk: missing ${n}`);
      return t;
    };
    this.resampleKernel = host("frontend.resample_44100");
    this.window = host("frontend.window");
    this.melBanks = host("frontend.mel_banks");
    const m = w.meta;
    this.preemph = Number(m["preemphasis"]);
    this.waveScale = Number(m["waveform_scale"]);
    this.logFloor = Number(m["log_floor"]);
    this.lnEps = Number(m["ln_eps"]);
    this.varFloor = Number(m["pool_var_floor"]);
    const lim = gpu.device.limits;
    this.maxBytes = Math.min(lim.maxStorageBufferBindingSize, lim.maxBufferSize);
    const maxT = Math.floor(this.maxBytes / (MAX_ROW_FLOATS * 4));
    this.maxSeconds = Math.min(60, Math.floor(maxT / 100));
    if (this.maxSeconds < 1) throw new Error(`${ERROR} (maximum 0 seconds)`);
  }
  /** Longest clip (seconds) whose stage-1 activations fit the device's storage-buffer limits; longer clips are cropped. */
  maxSeconds;
  maxBytes;
  progs = /* @__PURE__ */ new Map();
  queue = Promise.resolve();
  resampleKernel;
  window;
  melBanks;
  preemph;
  waveScale;
  logFloor;
  lnEps;
  varFloor;
  static async load(gpu, base, onProgress2, cache = true) {
    const w = await loadModel(gpu, base, "spk", onProgress2, cache);
    checkMeta(w.meta);
    const bnScale = await gpu.read(w.get("bn.scale").buf, 0, 2 * FEAT * 4);
    const bnShift = await gpu.read(w.get("bn.shift").buf, 0, 2 * FEAT * 4);
    const linear = await gpu.read(w.get("linear.weight").buf, 0, EMB * 2 * FEAT * 4);
    return new _SpeakerEncoder(gpu, w, { bnScale, bnShift, linear });
  }
  /** 192-d speaker embedding (not normalized) of mono 44.1 kHz audio; at most maxSeconds are used, so a longer clip (a
   *  speech-edit source of up to EDIT_MAX_SECONDS) embeds its first maxSeconds. */
  async embed(pcm44k) {
    const { fbank, T } = this.features(pcm44k);
    const { embedding } = await this.run(fbank, T);
    if (!embedding.every(Number.isFinite)) throw new Error(ERROR);
    return embedding;
  }
  /** Kaldi fbank [T][80] (log mel, before CMN) of the first maxSeconds of 44.1 kHz audio resampled to 16 kHz. */
  features(pcm44k) {
    const rs = new Resampler(this.resampleKernel, 441, 160, 17);
    const a = rs.push(pcm44k.subarray(0, (this.maxSeconds + 1) * 44100)), z = rs.flush();
    const n = Math.min(a.length + z.length, MAX_SAMPLES_16K, this.maxSeconds * 16e3);
    if (n < FRAME_LEN) throw new Error("spk: audio shorter than 25 ms");
    const wav = new Float32Array(n);
    wav.set(a.subarray(0, n));
    if (n > a.length) wav.set(z.subarray(0, n - a.length), a.length);
    const T = 1 + Math.floor((n - FRAME_LEN) / FRAME_SHIFT);
    const fbank = new Float32Array(T * N_MELS);
    const x = new Float64Array(FRAME_LEN), re = new Float64Array(N_FFT), im = new Float64Array(N_FFT);
    const power = new Float64Array(BINS);
    const { preemph, waveScale, window: win, melBanks, logFloor } = this;
    for (let t = 0; t < T; t++) {
      const off = t * FRAME_SHIFT;
      let mean = 0;
      for (let j = 0; j < FRAME_LEN; j++) {
        x[j] = wav[off + j] * waveScale;
        mean += x[j];
      }
      mean /= FRAME_LEN;
      for (let j = 0; j < FRAME_LEN; j++) x[j] -= mean;
      re.fill(0);
      im.fill(0);
      for (let j = FRAME_LEN - 1; j >= 1; j--) re[j] = (x[j] - preemph * x[j - 1]) * win[j];
      re[0] = (x[0] - preemph * x[0]) * win[0];
      fft512(re, im);
      for (let k = 0; k < BINS; k++) power[k] = re[k] * re[k] + im[k] * im[k];
      for (let b = 0; b < N_MELS; b++) {
        const row = b * BINS;
        let acc = 0;
        for (let k = 0; k < BINS; k++) acc += melBanks[row + k] * power[k];
        fbank[t * N_MELS + b] = Math.log(Math.max(acc, logFloor));
      }
    }
    return { fbank, T };
  }
  /** Per-utterance CMN of `fbank` [T][80], the network, then BN + linear on the host in f64. `capture` also reads
   *  back the four stage outputs (feat_1..4, [T][2560]). Runs serially. */
  run(fbank, T, capture = false) {
    const job = this.queue.then(() => this.runNow(fbank, T, capture));
    this.queue = job.catch(() => {
    });
    return job;
  }
  async runNow(fbank, T, capture) {
    if (fbank.length !== T * N_MELS) throw new Error("spk: fbank must be [T][80]");
    if (T * MAX_ROW_FLOATS * 4 > this.maxBytes) throw new Error(`${ERROR} (maximum ${this.maxSeconds} seconds)`);
    const cmn = new Float32Array(T * N_MELS);
    for (let b = 0; b < N_MELS; b++) {
      let mean = 0;
      for (let t = 0; t < T; t++) mean += fbank[t * N_MELS + b];
      mean /= T;
      for (let t = 0; t < T; t++) cmn[t * N_MELS + b] = fbank[t * N_MELS + b] - mean;
    }
    const rec = this.program(T, capture);
    this.gpu.write(rec.input, 0, cmn);
    const [pooled, ...feats] = await rec.prog.run(this.gpu, [
      { buf: rec.pooled, offset: 0, bytes: 2 * FEAT * 4 },
      ...rec.feats.map((buf) => ({ buf, offset: 0, bytes: T * FEAT * 4 }))
    ]);
    const { bnScale, bnShift, linear } = this.head;
    const pbn = new Float64Array(2 * FEAT);
    for (let i = 0; i < 2 * FEAT; i++) pbn[i] = pooled[i] * bnScale[i] + bnShift[i];
    const embedding = new Float32Array(EMB);
    for (let o = 0; o < EMB; o++) {
      const row = o * 2 * FEAT;
      let acc = 0;
      for (let i = 0; i < 2 * FEAT; i++) acc += linear[row + i] * pbn[i];
      embedding[o] = acc;
    }
    return { embedding, pooled, feats };
  }
  /** Recorded program for T frames; the last PROGRAM_CACHE are kept. */
  program(T, capture) {
    const key = `${T}:${capture ? 1 : 0}`;
    let rec = this.progs.get(key);
    if (rec) {
      this.progs.delete(key);
    } else {
      rec = this.record(T, capture);
      if (this.progs.size >= PROGRAM_CACHE) {
        const [oldKey, old] = this.progs.entries().next().value;
        old.prog.destroy();
        this.progs.delete(oldKey);
      }
    }
    this.progs.set(key, rec);
    return rec;
  }
  record(T, capture) {
    const b = new Builder(this.gpu);
    const B = (n) => this.w.get(n).buf;
    const input = b.buf(T * N_MELS * 4, "spk.in");
    const streams = [b.buf(T * FEAT * 4, "spk.s0"), b.buf(T * FEAT * 4, "spk.s1")];
    const fused = b.buf(T * FEAT * 4, "spk.fused");
    const pooled = b.buf(2 * FEAT * 4, "spk.pooled");
    const feats = capture ? MECT_B2.map((_, s) => b.buf(T * FEAT * 4, `spk.feat${s + 1}`)) : [];
    gconv3x3(
      b,
      input,
      B("fe.head.conv.weight"),
      streams[0],
      { T_in: T, F_in: N_MELS, IC: 1, OC: IN_C, a: 1, s_f: 1, s_t: 1 },
      { bias: B("fe.head.conv.bias"), scale: B("fe.head.bn.scale"), shift: B("fe.head.bn.shift") }
    );
    let cur = 0, C = IN_C, F = N_MELS;
    MECT_B2.forEach((stage, s) => {
      stage.forEach((cfg, k) => {
        [C, F] = this.block(b, streams[cur], streams[cur ^ 1], T, C, F, cfg, `fe.b${s + 1}.${k}.`);
        cur ^= 1;
        b.split();
      });
      denseFuse(b, streams[cur], B("fe.dense_w"), fused, T, FEAT, s);
      if (capture) b.copy(streams[cur], 0, feats[s], 0, T * FEAT * 4);
    });
    const p1 = b.tmp(T * 128 * 4, "spk.pool1");
    const att = streams[cur ^ 1];
    gemmF32(b, fused, this.w.get("pool.l1.weight"), p1, { T, O: 128, IC: FEAT, act: ACT.tanh }, { bias: B("pool.l1.bias") });
    gemmF32(b, p1, this.w.get("pool.l2.weight"), att, { T, O: FEAT, IC: 128 }, { bias: B("pool.l2.bias") });
    astpPool(b, att, fused, pooled, T, FEAT, this.varFloor);
    return { prog: b.finish(), input, pooled, feats };
  }
  /** One MECT block on stream X ([T][F][C], F*C = 2560) into stream Y; returns the output [C, F]. */
  block(b, X, Y, T, cIn, fIn, cfg, p) {
    const w = this.w;
    const B = (n) => w.get(n).buf;
    let y = X, Tc = T, C = cIn, F = fIn;
    for (let r = 0; r < cfg.cnn; r++) {
      const out = this.resBlock(b, y, Tc, F, C, `${p}cnn.${r}.`, r === 0 ? cfg.sF : 1, r === 0 ? cfg.sT : 1);
      if (y !== X) b.release(y);
      y = out.buf;
      Tc = out.T;
      F = out.F;
      C = out.C;
    }
    if (w.has(p + "reduce.weight")) {
      const red = w.get(p + "reduce.weight"), cOut = red.shape[3];
      const R = b.tmp(Tc * F * cOut * 4, "spk.reduce");
      gemmF32(
        b,
        y,
        red,
        R,
        { T: Tc * F, O: cOut, IC: C },
        { bias: B(p + "reduce.bias"), scale: B(p + "reduce.bn.scale"), shift: B(p + "reduce.bn.shift") }
      );
      b.release(y);
      y = R;
      C = cOut;
    }
    if (C * F !== FEAT || cIn * fIn !== FEAT) throw new Error(LAYOUT_ERROR);
    const x2 = y, T2 = Tc;
    const hs = T2 * HIDDEN * 4, pad = POS_K >> 1;
    const hA = b.tmp(hs, "spk.hA"), hB = b.tmp(hs, "spk.hB"), hC = b.tmp(hs, "spk.hC");
    const q = b.tmp(hs, "spk.q"), k = b.tmp(hs, "spk.k"), v = b.tmp(hs, "spk.v"), at = b.tmp(hs, "spk.att");
    const hp = b.tmp((T2 + 2 * pad) * HIDDEN * 4, "spk.hp");
    const lg = b.tmp(T2 * 4 * 4, "spk.gate"), ex = b.tmp(T2 * 4 * HIDDEN * 4, "spk.experts"), mix = b.tmp(hs, "spk.mix");
    const lin = (x, n, out, O, IC, o = {}) => gemmF32(
      b,
      x,
      w.get(n + ".weight"),
      out,
      { T: T2, O, IC, act: o.act, alpha: o.alpha },
      { bias: o.bias === false ? void 0 : B(n + ".bias"), res: o.res }
    );
    const ln = (x, n, out) => layernorm(b, x, B(n + ".weight"), B(n + ".bias"), out, T2, HIDDEN, this.lnEps);
    lin(x2, p + "rproj", hA, HIDDEN, FEAT);
    ln(hA, p + "rproj.ln", hB);
    b.clear(hp, 0, pad * HIDDEN * 4);
    b.copy(hB, 0, hp, pad * HIDDEN * 4, hs);
    b.clear(hp, (pad + T2) * HIDDEN * 4, pad * HIDDEN * 4);
    dwconv(b, hp, B(p + "pos.dw.weight"), hA, T2, HIDDEN, POS_K, B(p + "pos.dw.bias"), ACT.gelu);
    lin(hA, p + "pos.pw", hC, HIDDEN, HIDDEN, { res: hB });
    const hd = HIDDEN / N_HEADS;
    lin(hC, p + "attn.q", q, HIDDEN, HIDDEN, { alpha: 1 / Math.sqrt(hd) });
    lin(hC, p + "attn.k", k, HIDDEN, HIDDEN);
    lin(hC, p + "attn.v", v, HIDDEN, HIDDEN);
    attention(b, q, k, v, at, { n: T2, nh: N_HEADS, nkv: N_HEADS, hd, window: T2, ring: T2, scale: 1, pos0: T2 - 1 });
    lin(at, p + "attn.o", hA, HIDDEN, HIDDEN, { res: hC });
    ln(hA, p + "ln1", hB);
    gemmF32(b, hB, w.get(p + "moe.gate.weight"), lg, { T: T2, O: 4, IC: HIDDEN });
    gemmF32(b, hB, w.get(p + "moe.experts.weight"), ex, { T: T2, O: 4 * HIDDEN, IC: HIDDEN, act: ACT.newgelu });
    moeDenseMix(b, lg, ex, mix, T2);
    lin(mix, p + "ffn_out", hA, HIDDEN, HIDDEN, { res: hB });
    ln(hA, p + "ln2", hC);
    const E = b.tmp(T2 * FEAT * 4, "spk.e");
    lin(hC, p + "eproj", E, FEAT, HIDDEN, { res: x2 });
    upsampleAdd(b, E, X, Y, T, FEAT, cfg.sT);
    for (const t of [x2, hA, hB, hC, q, k, v, at, hp, lg, ex, mix, E]) b.release(t);
    return [C, F];
  }
  /** torch BasicResBlock: relu(BN(pw1(gconv1(x)))) -> relu(BN(pw2(gconv2(.))) + shortcut). */
  resBlock(b, x, T, F, IC, q, sF, sT) {
    const w = this.w;
    const B = (n2) => w.get(n2).buf;
    const c1 = w.get(q + "conv1.weight"), c2 = w.get(q + "conv2.weight");
    const oc = c1.shape[3];
    const T2 = Math.floor((T - 1) / sT) + 1, F2 = Math.floor((F - 1) / sF) + 1;
    const n = T2 * F2 * oc * 4;
    const A = b.tmp(n, "spk.rA"), Bf = b.tmp(n, "spk.rB");
    gconv3x3(b, x, c1.buf, A, { T_in: T, F_in: F, IC, OC: oc, a: c1.shape[2], s_f: sF, s_t: sT });
    gemmF32(
      b,
      A,
      w.get(q + "pw1.weight"),
      Bf,
      { T: T2 * F2, O: oc, IC: oc, act: ACT.relu, actAfterShift: true },
      { bias: B(q + "pw1.bias"), scale: B(q + "bn1.scale"), shift: B(q + "bn1.shift") }
    );
    gconv3x3(b, Bf, c2.buf, A, { T_in: T2, F_in: F2, IC: oc, OC: oc, a: c2.shape[2], s_f: 1, s_t: 1 });
    let res = x, sc = null;
    if (w.has(q + "sc.weight")) {
      let src = x;
      if (sT > 1) {
        src = b.tmp(T2 * F * IC * 4, "spk.sub");
        subsampleRows(b, x, src, T2, F * IC, sT);
      }
      sc = b.tmp(n, "spk.sc");
      gemmF32(
        b,
        src,
        w.get(q + "sc.weight"),
        sc,
        { T: T2 * F2, O: oc, IC, x_stride: sF * IC },
        { scale: B(q + "sc.bn.scale"), shift: B(q + "sc.bn.shift") }
      );
      if (src !== x) b.release(src);
      res = sc;
    } else if (sF > 1 || sT > 1 || IC !== oc) {
      throw new Error(LAYOUT_ERROR);
    }
    gemmF32(
      b,
      A,
      w.get(q + "pw2.weight"),
      Bf,
      { T: T2 * F2, O: oc, IC: oc, act: ACT.relu, actAfterShift: true },
      { bias: B(q + "pw2.bias"), scale: B(q + "bn2.scale"), shift: B(q + "bn2.shift"), res }
    );
    b.release(A);
    if (sc) b.release(sc);
    return { buf: Bf, T: T2, F: F2, C: oc };
  }
};

// src/client.ts
var worker = new Worker(new URL("./worker.js", import.meta.url), { type: "module" });
var AUDIO_ROUTES = {
  "/v2/speakers": { field: "speaker_audio_base64", maxSeconds: REFERENCE_AUDIO_MAX_SECONDS },
  "/v2/generate": { field: "speaker_audio_base64", maxSeconds: REFERENCE_AUDIO_MAX_SECONDS },
  "/v1/audio/speech": { field: "speaker_audio_base64", maxSeconds: REFERENCE_AUDIO_MAX_SECONDS },
  "/v2/edit": { field: "audio_base64", maxSeconds: EDIT_MAX_SECONDS },
  "/v2/edit/align": { field: "audio_base64", maxSeconds: EDIT_MAX_SECONDS }
};
var codecWorker = new Worker(new URL("./codec-worker.js", import.meta.url), { type: "module" });
var pending = /* @__PURE__ */ new Map();
var nextId = 1;
var ready = false;
var initPromise = null;
var initResolve = null;
var initReject = null;
var onProgress = null;
var fatalCbs = [];
var encoderCbs = [];
var send = (m, transfer = []) => worker.postMessage(m, transfer);
worker.onmessage = (ev) => {
  const m = ev.data;
  switch (m.type) {
    case "progress": {
      const { type: _, ...p } = m;
      if (!ready) onProgress?.(p);
      else for (const cb of encoderCbs) cb(p);
      break;
    }
    case "ready":
      ready = true;
      initResolve?.();
      break;
    case "fatal":
      if (!ready) initReject?.(new Error(m.message));
      else for (const cb of fatalCbs) cb(m.message);
      break;
    case "res": {
      const p = pending.get(m.id);
      if (!p) break;
      const body = new ReadableStream({ start: (c) => {
        p.controller = c;
      } });
      p.resolve(new Response(body, { status: m.status, headers: m.headers }));
      break;
    }
    case "chunk":
      pending.get(m.id)?.controller?.enqueue(new Uint8Array(m.data));
      break;
    case "end":
      pending.get(m.id)?.controller?.close();
      pending.delete(m.id);
      break;
  }
};
worker.onerror = (ev) => {
  const msg = ev.message || "engine worker failed to start";
  if (!ready) initReject?.(new Error(msg));
  else for (const cb of fatalCbs) cb(msg);
};
codecWorker.onerror = (ev) => {
  const msg = "codec worker failed: " + (ev.message || "did not start");
  if (!ready) initReject?.(new Error(msg));
  else for (const cb of fatalCbs) cb(msg);
};
async function decodeTo44k(bytes, maxSeconds = REFERENCE_AUDIO_MAX_SECONDS) {
  const probe = new OfflineAudioContext(1, 1, SAMPLE_RATE);
  const decoded = await probe.decodeAudioData(bytes);
  const len = Math.min(Math.ceil(decoded.duration * SAMPLE_RATE), maxSeconds * SAMPLE_RATE);
  if (len <= 0) return { pcm: new Float32Array(0), seconds: decoded.duration };
  const ctx = new OfflineAudioContext(1, len, SAMPLE_RATE);
  const src = ctx.createBufferSource();
  src.buffer = decoded;
  src.connect(ctx.destination);
  src.start();
  const out = await ctx.startRendering();
  return { pcm: out.getChannelData(0).slice(0, len), seconds: decoded.duration };
}
async function defaultVoicesPcm(base) {
  const voicesBase = new URL("voices/", base).href;
  const voices = await fetchJson(voicesBase + "voices.json");
  const out = {};
  await Promise.all(voices.map(async (v) => {
    try {
      const r = await fetch(new URL(v.file, voicesBase).href);
      if (r.ok) out[v.id] = (await decodeTo44k(await r.arrayBuffer())).pcm;
    } catch (e) {
      console.warn(`zonos3-web: default voice ${v.file} did not decode`, e);
    }
  }));
  return out;
}
var engine = {
  init(progress, opts = {}) {
    onProgress = progress;
    initPromise ??= (async () => {
      if (!("gpu" in navigator) || !navigator.gpu) throw new Error("WebGPU is not available in this browser");
      const base = opts.base ?? modelsBaseUrl();
      const voicesPcm = await defaultVoicesPcm(base);
      const started = Promise.withResolvers();
      initResolve = started.resolve;
      initReject = started.reject;
      const ch = new MessageChannel();
      codecWorker.postMessage({ type: "port" }, [ch.port2]);
      send(
        { type: "init", base, cache: opts.cache ?? true, voicesPcm, codecPort: ch.port1 },
        [...Object.values(voicesPcm).map((p) => p.buffer), ch.port1]
      );
      await started.promise;
    })().catch((e) => {
      initPromise = null;
      throw e;
    });
    return initPromise;
  },
  onFatal(cb) {
    fatalCbs.push(cb);
  },
  onEncoderProgress(cb) {
    encoderCbs.push(cb);
  }
};
async function requestPcm(body, route) {
  if (!body) return void 0;
  let json;
  try {
    json = JSON.parse(new TextDecoder().decode(body));
  } catch {
    return void 0;
  }
  if (!json || typeof json !== "object" || !(route.field in json)) return void 0;
  const v = Reflect.get(json, route.field);
  if (typeof v !== "string" || !v.trim()) return void 0;
  const bytes = b64DecodeStrict(v);
  if (!bytes) return void 0;
  try {
    const decoded = await decodeTo44k(bytes.slice().buffer, route.maxSeconds);
    return decoded.pcm.length ? decoded : void 0;
  } catch {
    return void 0;
  }
}
async function localFetch(input, init) {
  const req = input instanceof Request ? input : null;
  const url = new URL(req ? req.url : String(input), location.href);
  const path = url.pathname + url.search;
  const method = (init?.method ?? req?.method ?? "GET").toUpperCase();
  const headers = {};
  new Headers(init?.headers ?? req?.headers).forEach((v, k) => {
    headers[k.toLowerCase()] = v;
  });
  let body = null;
  if (init?.body !== void 0 && init.body !== null) body = await new Response(init.body).arrayBuffer();
  else if (req && method !== "GET" && method !== "HEAD") body = await req.arrayBuffer();
  if (body && body.byteLength === 0) body = null;
  const route = method === "POST" ? AUDIO_ROUTES[url.pathname] : void 0;
  const audio = route ? await requestPcm(body, route) : void 0;
  const signal = init?.signal ?? req?.signal ?? null;
  const id = nextId++;
  const { promise, resolve, reject } = Promise.withResolvers();
  const p = { resolve, reject };
  pending.set(id, p);
  if (signal) {
    const onAbort = () => {
      send({ type: "abort", id });
      const err = new DOMException("The operation was aborted.", "AbortError");
      if (p.controller) {
        try {
          p.controller.error(err);
        } catch {
        }
      } else reject(err);
      pending.delete(id);
    };
    if (signal.aborted) {
      onAbort();
      return promise;
    }
    signal.addEventListener("abort", onAbort, { once: true });
  }
  const transfer = [];
  if (body) transfer.push(body);
  if (audio) transfer.push(audio.pcm.buffer);
  send({ type: "req", id, method, path, headers, body, pcm: audio?.pcm, pcmSeconds: audio?.seconds }, transfer);
  return promise;
}
var encoder;
async function extract(samples, base) {
  encoder ??= initGpu().then((device) => SpeakerEncoder.load(new Gpu(device), base, void 0, false));
  return (await encoder).embed(samples);
}
export {
  decodeTo44k,
  engine,
  extract,
  localFetch
};
