use super::*;
mod qlie31;
mod qlie_keys;

const PACK_MAGIC_V1: &[u8] = b"FilePackVer1.0\0\0";
const PACK_MAGIC_V2: &[u8] = b"FilePackVer2.0\0\0";
const PACK_MAGIC_V3: &[u8] = b"FilePackVer3.0\0\0";
const PACK_MAGIC_V31: &[u8] = b"FilePackVer3.1\0\0";
pub(super) fn probe_pack(s: &dyn AssetReader) -> Result<bool> {
    let n = length(s)?;
    if n < 28 {
        return Ok(false);
    }
    let sig = bytes(s, n - 28, 16, 16)?;
    Ok(matches!(
        sig.as_slice(),
        PACK_MAGIC_V1 | PACK_MAGIC_V2 | PACK_MAGIC_V3 | PACK_MAGIC_V31
    ))
}
fn pack_filename(raw: &[u8]) -> Result<String> {
    if let Ok(name) = sjis(raw) {
        return Ok(name);
    }
    if let Some(name) = encoding_rs::GB18030.decode_without_bom_handling_and_without_replacement(raw) {
        return Ok(name.into_owned());
    }
    if let Ok(name) = std::str::from_utf8(raw) {
        return Ok(name.to_owned());
    }
    anyhow::bail!("invalid QLiE archive filename encoding")
}
fn padd(a: u64, b: u64) -> u64 {
    u64::from((a as u32).wrapping_add(b as u32))
        | (u64::from((a >> 32) as u32).wrapping_add(u64::from((b >> 32) as u32)) & 0xffffffff) << 32
}
fn padw(a: u64, b: u64) -> u64 {
    (0..4).fold(0, |o, i| {
        o | (((a >> (i * 16)) as u16).wrapping_add((b >> (i * 16)) as u16) as u64) << (i * 16)
    })
}
fn padb(a: u64, b: u64) -> u64 {
    (0..8).fold(0, |o, i| {
        o | (((a >> (i * 8)) as u8).wrapping_add((b >> (i * 8)) as u8) as u64) << (i * 8)
    })
}
fn derive_seed(b: &[u8]) -> u32 {
    let (mut key, mut result) = (0u64, 0u64);
    for word in b.chunks_exact(8) {
        key = padw(key, 0x0307030703070307);
        result = padw(result, u64::from_le_bytes(word.try_into().unwrap()) ^ key);
    }
    (result ^ (result >> 32)) as u32
}
struct QlieMt {
    state: [u32; 64],
    at: usize,
}
impl QlieMt {
    fn new(seed: u32) -> Self {
        let mut s = [0u32; 64];
        s[0] = seed;
        for i in 1..64 {
            s[i] = (s[i - 1] ^ (s[i - 1] >> 30))
                .wrapping_mul(1712438297)
                .wrapping_add(i as u32)
        }
        Self { state: s, at: 64 }
    }
    fn xor(&mut self, b: &[u8]) {
        for (s, k) in self.state.iter_mut().zip(b.chunks_exact(4)) {
            *s ^= u32::from_le_bytes(k.try_into().unwrap());
        }
    }
    fn next(&mut self) -> u32 {
        if self.at >= 64 {
            for i in 0..63 {
                let y = (self.state[i] & 0x80000000) | ((self.state[i + 1] & 0x7fffffff) >> 1);
                self.state[i] = self.state[(i + 39) % 64]
                    ^ y
                    ^ if self.state[i + 1] & 1 != 0 {
                        0x9908b0df
                    } else {
                        0
                    };
            }
            let y = (self.state[63] & 0x80000000) | ((self.state[0] & 0x7fffffff) >> 1);
            self.state[63] = self.state[38]
                ^ y
                ^ if self.state[63] & 1 != 0 {
                    0x9908b0df
                } else {
                    0
                };
            self.at = 0;
        }
        let mut y = self.state[self.at];
        self.at += 1;
        y ^= y >> 11;
        y ^= (y << 7) & 0x9c4f88e3;
        y ^= (y << 15) & 0xe7f70000;
        y ^= y >> 18;
        y
    }
    fn wide(&mut self) -> u64 {
        let lo = self.next();
        u64::from(lo) | (u64::from(self.next()) << 32)
    }
}
fn pack_decrypt(
    b: &[u8],
    seed: u32,
    name: &[u8],
    key1: Option<&[u8]>,
    key2: Option<&[u8]>,
) -> Vec<u8> {
    let mut out = b.to_vec();
    if key1.is_none() && key2.is_none() {
        crysirror_resource::lane_feedback::decrypt(&mut out, seed);
        return out;
    }
    let (mut mutator, mut state) = (0x85f532u32, 0x33f641u32);
    for (i, b) in name.iter().enumerate() {
        mutator = mutator.wrapping_add(u32::from(*b) * (i as u8 as u32));
        state ^= mutator;
    }
    let n = b.len() as u32;
    state = state.wrapping_add(
        seed ^ (7u32
            .wrapping_mul(n & 0xffffff)
            .wrapping_add(n)
            .wrapping_add(mutator)
            .wrapping_add(mutator ^ n ^ 0x8f32dc)),
    );
    state = (state & 0xffffff).wrapping_mul(9);
    if key2.is_some_and(|k| !k.is_empty()) {
        state ^= 0x453a
    }
    let mut mt = QlieMt::new(state);
    if let Some(k) = key1 {
        mt.xor(k)
    }
    if let Some(k) = key2 {
        mt.xor(k)
    }
    let table: [u64; 16] = std::array::from_fn(|_| mt.wide());
    for _ in 0..9 {
        mt.next();
    }
    let mut state = mt.wide();
    let mut at = mt.next() as usize % 16;
    for w in out.chunks_exact_mut(8) {
        state ^= table[at];
        state = padd(state, table[at]);
        let v = u64::from_le_bytes(w.try_into().unwrap()) ^ state;
        w.copy_from_slice(&v.to_le_bytes());
        state = padb(state, v) ^ v;
        state = (state << 1) & 0xfffffffefffffffe;
        state = padw(state, v);
        at = (at + 1) % 16;
    }
    out
}
pub(super) fn pack_decompress(b: &[u8], size: usize) -> Result<Vec<u8>> {
    let mut c = Cursor::new(b);
    ensure!(
        c.take(4)? == b"1PC\xff",
        "invalid QLiE compression magic / decryption profile"
    );
    let short = c.le32()? > 0;
    ensure!(c.le32()? as usize == size, "QLiE compressed file size");
    let mut out = Vec::with_capacity(size);
    while c.left() > 0 {
        let mut d1 = std::array::from_fn::<u8, 256, _>(|i| i as u8);
        let mut d2 = [0u8; 256];
        let mut d = 0;
        while d < 256 {
            let mut count = c.u8()? as usize;
            if count > 127 {
                d += count - 127;
                count = 0;
                if d >= 256 {
                    break;
                }
            }
            for _ in 0..=count {
                ensure!(d < 256, "QLiE dictionary overrun");
                d1[d] = c.u8()?;
                if d1[d] as usize != d {
                    d2[d] = c.u8()?
                }
                d += 1;
            }
        }
        let mut left = if short {
            c.le16()? as usize
        } else {
            c.le32()? as usize
        };
        let mut stack = Vec::new();
        let mut steps = 0usize;
        while out.len() < size {
            steps += 1;
            ensure!(
                steps <= size.saturating_mul(512).saturating_add(1),
                "cyclic QLiE dictionary"
            );
            let d = if let Some(d) = stack.pop() {
                d
            } else {
                if left == 0 {
                    break;
                }
                left -= 1;
                c.u8()?
            };
            let index = d as usize;
            if d1[index] == d {
                out.push(d)
            } else {
                ensure!(stack.len() < 256, "QLiE dictionary stack overflow");
                stack.push(d2[index]);
                stack.push(d1[index]);
            }
        }
    }
    ensure!(out.len() == size, "QLiE decompressed size mismatch");
    Ok(out)
}
#[derive(Clone, Copy, Eq, PartialEq)]
enum PackVersion {
    V1,
    V2,
    V3,
}
pub(super) fn pack(s: &dyn AssetReader, cx: &DecodeContext) -> Result<Vec<Row>> {
    let tail = length(s)?
        .checked_sub(28)
        .context("truncated QLiE footer")?;
    let sig = bytes(s, tail, 16, 16)?;
    if sig.as_slice() == PACK_MAGIC_V31 {
        return qlie31::open(s, cx);
    }
    let version = match sig.as_slice() {
        PACK_MAGIC_V1 => PackVersion::V1,
        PACK_MAGIC_V2 => PackVersion::V2,
        PACK_MAGIC_V3 => PackVersion::V3,
        _ => anyhow::bail!("QLiE footer signature"),
    };
    let n = u32_at(s, tail + 16)? as usize;
    limits(cx, n)?;
    let at = u64::from_le_bytes(bytes(s, tail + 20, 8, 8)?.try_into().unwrap());
    let len = tail.checked_sub(at).context("QLiE table offset")?;
    let table = index(s, cx, at, len)?;
    let mut c = Cursor::new(&table);
    let (name_seed, data_seed) = match version {
        PackVersion::V3 => {
            for _ in 0..n {
                let ns = c.le16()? as usize;
                c.take(ns + 28)?;
            }
            let hash_header = c.take(28)?;
            let hash14 = hash_header.starts_with(b"HashVer1.4\0");
            ensure!(
                hash14 || hash_header.starts_with(b"HashVer1.3\0"),
                "unsupported QLiE hash directory version"
            );
            let extra = c.le32()? as usize;
            c.take(extra)?;
            // HashVer1.4 adds 36 bytes before the 1024-byte key table. Native
            // 487FFC reads its trailer from EOF-1088, then derives the seed
            // from the first 256 bytes at EOF-1052.
            let seed_at = table.len().checked_sub(1024).context("QLiE key table")?;
            ensure!(
                c.at.checked_add(if hash14 { 72 } else { 36 }) == Some(seed_at),
                "QLiE hash/key trailer layout"
            );
            let seed = derive_seed(&table[seed_at..seed_at + 256]) & 0x0fffffff;
            c.at = 0;
            (seed, seed)
        }
        // Native TFilePack leaves the archive cipher seed zeroed for 1.0/2.0
        // and obfuscates entry names with 0xC4.
        PackVersion::V1 | PackVersion::V2 => (0xC4, 0),
    };
    let p = cx.parameters.get("qlie/pack");
    let (mut key1, mut key2) = qlie_keys::companions(cx)?;
    let basic = p.and_then(|p| p["basic"].as_bool()) == Some(true);
    ensure!(
        !basic || (key1.is_none() && key2.is_none()),
        "QLiE basic profile cannot also select external keys"
    );
    let mut specs = Vec::new();
    for _ in 0..n {
        let len = c.le16()? as usize;
        let mut name = c.take(len)?.to_vec();
        let x = ((name_seed ^ 0x3e).wrapping_add(len as u32)) as u8;
        for (i, b) in name.iter_mut().enumerate() {
            let i = (i + 1) as u8;
            *b ^= (i ^ x).wrapping_add(i);
        }
        let path = pack_filename(&name)?;
        let entry_at = c.le64()?;
        let stored = u64::from(c.le32()?);
        let size = u64::from(c.le32()?);
        let compressed = c.le32()? > 0;
        let encrypted = c.le32()? > 0;
        c.take(4)?;
        ensure!(
            entry_at.checked_add(stored).is_some_and(|end| end <= at),
            "QLiE entry overlaps index"
        );
        specs.push((path, name, entry_at, stored, size, compressed, encrypted));
    }
    if version == PackVersion::V1 {
        ensure!(c.left() == 0, "QLiE FilePack 1.0 index trailing bytes");
    }
    // Native archives can carry an updated fkey. Resolve it from this archive,
    // under the same bounded resource authority, without scanning a directory.
    // The scan also runs under the basic profile. Native engines read a
    // keyfile entry raw when no companion fkey exists (its "encrypted" flag
    // only marks the other entries), so decrypted and raw variants are
    // collected in priority order and validated against a real *encrypted*
    // compressed non-keyfile entry whenever one exists.
    let is_keyfile = |path: &str| {
        path.rsplit(['/', '\\'])
            .next()
            .unwrap_or(path)
            .contains("pack_keyfile")
    };
    let has_companion = key1.is_some() || key2.is_some();
    let mut saw_embedded_keyfile = false;
    let mut saw_lane_feedback_keyfile = false;
    let mut basic_verified = false;
    // (candidate_bytes, allow_without_encrypted_probe)
    let mut key_candidates: Vec<(Vec<u8>, bool)> = Vec::new();
    let mut key_bytes_total = 0u64;
    for (path, name, at, stored, size, compressed, encrypted) in &specs {
        if !is_keyfile(path) {
            continue;
        }
        saw_embedded_keyfile = true;
        key_bytes_total = key_bytes_total.checked_add((*size).max(*stored)).context("QLiE key size overflow")?;
        ensure!(key_bytes_total <= cx.limits.max_index_size, "QLiE key directory byte limit");
        ensure!(
            *size <= cx.limits.max_index_size && *size <= 1 << 20,
            "QLiE embedded key byte limit"
        );
        let raw = index(s, cx, *at, *stored)?;
        let mut variants: Vec<(Vec<u8>, bool)> = Vec::new();
        if *encrypted {
            let one = key1.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
            let two = key2.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
            let decrypted = pack_decrypt(&raw, data_seed, name, one.as_deref(), two.as_deref());
            if has_companion {
                // Caller supplied companion keys: prefer the decrypted keyfile,
                // only accepting raw if an encrypted compressed probe proves it.
                variants.push((decrypted, true));
                variants.push((raw.clone(), false));
            } else if basic {
                // Basic profile: native reads the keyfile raw; only accept
                // basic-decrypted if an encrypted compressed probe proves it.
                variants.push((raw.clone(), true));
                variants.push((decrypted, false));
            } else {
                // Neither companion keys nor basic profile: require a real
                // encrypted compressed probe before trusting an embedded keyfile.
                variants.push((raw.clone(), false));
            }
        } else {
            variants.push((raw.clone(), true));
        }
        let mut decoded_any_variant = false;
        for (idx_v, (mut data, fallback_ok)) in variants.into_iter().enumerate() {
            if *compressed {
                data = match pack_decompress(&data, *size as usize) {
                    Ok(data) => data,
                    Err(_) => continue,
                };
            }
            if data.len() as u64 == *size {
                decoded_any_variant = true;
                if *encrypted && *compressed && !has_companion && basic && idx_v == 1 {
                    saw_lane_feedback_keyfile = true;
                }
                key_candidates.push((data, fallback_ok));
            }
        }
        // Early FilePackVer3.0 (lane_feedback-only) archives still bundle a
        // DLL/key.fkey and compressed pack_keyfile_* encrypted with lane_feedback.
        // If companion/raw variants failed compression magic, test lane_feedback
        // with fallback_ok=false so a non-keyfile probe (or basic/companion empty-probe
        // verification) can confirm the lane_feedback profile.
        if *encrypted && *compressed && !decoded_any_variant {
            let lf = pack_decrypt(&raw, data_seed, name, None, None);
            if let Ok(decoded) = pack_decompress(&lf, *size as usize) {
                if decoded.len() as u64 == *size {
                    saw_lane_feedback_keyfile = true;
                    key_candidates.push((decoded, false));
                }
            }
        }
    }
    // Trust is earned, not assumed: an uncompressed keyfile passes the size
    // check trivially, so every candidate is validated against the smallest
    // real *encrypted* compressed non-keyfile entry. Excluding pack_keyfile
    // prevents probing a keyfile with itself, and requiring an encrypted probe
    // ensures an unencrypted entry cannot rubber-stamp ciphertext as key1.
    let mut probe: Option<(Vec<u8>, u64, u64, u64)> = None;
    // Probing runs during mount, before an entry is requested. A large movie
    // must not allocate its full decode buffer just to validate a key.
    let probe_budget = cx.limits.max_index_size.min(cx.limits.max_entry_size);
    for (path, name, at, stored, size, compressed, encrypted) in &specs {
        if !*compressed || !*encrypted || *size == 0 || is_keyfile(path)
            || *size > probe_budget || *stored > probe_budget
        {
            continue;
        }
        let better = match &probe {
            None => true,
            Some((_, _, best_stored, _)) => *stored < *best_stored,
        };
        if better {
            probe = Some((name.clone(), *at, *stored, *size));
        }
    }
    let probe_data = match &probe {
        Some((_, at, stored, _)) => Some(index(s, cx, *at, *stored)?),
        None => None,
    };
    let mut key_validated = false;
    for (candidate, fallback_ok) in key_candidates {
        let Ok(material) = crysirror_resource::KeyMaterial::new(candidate) else {
            continue;
        };
        let validated = match (&probe, &probe_data) {
            (Some((name, _, _, size)), Some(raw)) => {
                let one = material.with_bytes(|k| k.to_vec());
                let two = key2.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
                let data = pack_decrypt(raw, data_seed, name, Some(one.as_slice()), two.as_deref());
                match pack_decompress(&data, *size as usize) {
                    Ok(decoded) => decoded.len() as u64 == *size,
                    Err(_) => false,
                }
            }
            _ => fallback_ok,
        };
        if validated {
            key1 = Some(material);
            key_validated = true;
            break;
        }
    }
    if !key_validated {
        if let (Some((name, _, _, size)), Some(raw)) = (&probe, &probe_data) {
            let companion_ok = has_companion && {
                let one = key1.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
                let two = key2.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
                let data = pack_decrypt(raw, data_seed, name, one.as_deref(), two.as_deref());
                pack_decompress(&data, *size as usize)
                    .is_ok_and(|decoded| decoded.len() as u64 == *size)
            };
            if !companion_ok {
                let data = pack_decrypt(raw, data_seed, name, None, None);
                if pack_decompress(&data, *size as usize)
                    .is_ok_and(|decoded| decoded.len() as u64 == *size)
                {
                    key1 = None;
                    key2 = None;
                    basic_verified = true;
                }
            }
        } else if probe.is_none() && saw_lane_feedback_keyfile && (basic || has_companion) {
            key1 = None;
            key2 = None;
            basic_verified = true;
        }
    }
    let mut rows = Vec::new();
    let mut guessed_basic = 0usize;
    for (path, name, at, stored, size, compressed, encrypted) in specs {
        // `basic` is chosen by detection when the folder has neither a
        // companion fkey nor an executable key source, so an encrypted entry
        // decoded through it may really be fkey-layer ciphertext: it decrypts
        // "successfully" into garbage. Zero extents/Unsupported stay the plan;
        // the guess is counted and reported once below so a garbled screen has
        // an explanation in the log.
        if encrypted
            && basic
            && !basic_verified
            && key1.is_none()
            && key2.is_none()
            && !saw_embedded_keyfile
        {
            guessed_basic += 1;
        }
        let plan = if encrypted
            && key1.is_none()
            && key2.is_none()
            && !basic_verified
            && (!basic || saw_embedded_keyfile)
        {
            Plan::Unsupported("QLiE encrypted entry needs a decodable embedded keyfile, explicit basic=true without one, or a client key1_id/key2_id profile")
        } else if encrypted || compressed {
            let (k1, k2) = (key1.clone(), key2.clone());
            decode(move |b, e| {
                let data = if encrypted {
                    let one = k1.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
                    let two = k2.as_ref().map(|k| k.with_bytes(|k| k.to_vec()));
                    pack_decrypt(b, data_seed, &name, one.as_deref(), two.as_deref())
                } else {
                    b.to_vec()
                };
                if compressed {
                    pack_decompress(&data, e.size as usize)
                } else {
                    Ok(data)
                }
            })
        } else {
            Plan::Raw
        };
        rows.push(Row::packed(path, at, stored, size, plan));
    }
    if guessed_basic > 0 {
        log::warn!(
            "QLiE: {guessed_basic} encrypted entries decoded with the assumed basic cipher \
             (no fkey, no executable); output may be garbage if the pack really uses fkey"
        );
    }
    Ok(rows)
}
