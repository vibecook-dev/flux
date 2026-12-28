//! A colour sort key is ordered high to low so that both NULL (not
//! sampled) and zero (no usable pixels) follow real colours. Its low
//! 24 bits are the RGB value for the lens's tiny placeholder.
use super::{source, Source};
use crate::{Request, Result, Writer};
use flux_core::api::Id;
use rusqlite::{params, Connection};

const BASE83: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#$%*+,-.:;=?@[]^_{|}~";

fn average(hash: &str) -> Option<[u8; 3]> {
    let mut value = 0u32;
    for digit in hash.as_bytes().get(2..6)? {
        value = value * 83 + BASE83.iter().position(|d| d == digit)? as u32;
    }
    (value <= 0xffffff).then_some([(value >> 16) as u8, (value >> 8) as u8, value as u8])
}

pub(super) fn placeholder(key: Option<i64>) -> Option<String> {
    let mut value = key.filter(|k| *k > 0)? & 0xffffff;
    let mut bytes = *b"000000";
    for digit in bytes[2..].iter_mut().rev() {
        *digit = BASE83[(value % 83) as usize];
        value /= 83;
    }
    String::from_utf8(bytes.to_vec()).ok()
}

/// Match web/src/lens/sections.ts: rotate the hue circle 30 degrees,
/// then place low-saturation colours in decreasing luminance order.
fn key(rgb: [u8; 3]) -> i64 {
    let [r, g, b] = rgb.map(|v| f64::from(v) / 255.);
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let delta = max - min;
    let order = if delta == 0. || delta < 0.16 * (1. - (max + min - 1.).abs()) {
        let [lr, lg, lb] = [r, g, b].map(|v| {
            if v <= 0.03928 {
                v / 12.92
            } else {
                ((v + 0.055) / 1.055).powf(2.4)
            }
        });
        let light = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;
        1000. + (1. - light) * 100.
    } else {
        let h = if max == r {
            (g - b) / delta
        } else if max == g {
            (b - r) / delta + 2.
        } else {
            (r - g) / delta + 4.
        };
        (h * 60. + 330.).rem_euclid(360.)
    };
    let [r, g, b] = rgb;
    ((1_100_001 - (order * 1000.).round() as i64) << 24) | i64::from(u32::from_be_bytes([0, r, g, b]))
}

pub struct ColourSample {
    pub id: Id,
    /// None for a permanently undecodable source. A transient read error
    /// is never submitted here and can be retried on a future request.
    pub rgb: Option<[u8; 3]>,
}

pub fn pending_colours(c: &Connection, library: Id) -> Result<u64> {
    Ok(c.prepare_cached(
        "SELECT coalesce((SELECT sum(n-videos) FROM photo_month WHERE library_id=?1),0)
                - colours_done FROM library WHERE id=?1",
    )?
    .query_row([library], |r| r.get::<_, i64>(0))? as u64)
}

pub fn colour_batch(c: &Connection, library: Id, after: Id) -> Result<Vec<Source>> {
    let tx = c.unchecked_transaction()?;
    let mut q = tx.prepare_cached(
        "SELECT p.id FROM photo p JOIN root r ON r.id=p.root_id
         WHERE p.library_id=? AND p.media=0 AND p.colour IS NULL AND p.taken IS NOT NULL
           AND p.id>? AND p.pending=0 AND r.state='available' ORDER BY p.id LIMIT 32",
    )?;
    let mut rows = q.query([library, after])?;
    let mut batch = Vec::new();
    while let Some(r) = rows.next()? {
        batch.push(source(&tx, r.get(0)?)?);
    }
    Ok(batch)
}

pub fn video_colours_missing(c: &Connection, library: Id) -> Result<bool> {
    Ok(c.prepare_cached(
        "SELECT 1 FROM photo WHERE library_id=? AND media=1 AND colour IS NULL AND taken IS NOT NULL LIMIT 1",
    )?
    .exists([library])?)
}

impl Writer {
    /// The ID belongs to exactly one revision. If a scan replaced it the
    /// UPDATE matches nothing and never attaches stale pixels to a new file.
    pub fn save_colours(&self, batch: Vec<ColourSample>) -> Request<()> {
        self.exec_quiet(move |c| {
            let mut save =
                c.prepare_cached("UPDATE photo SET colour=? WHERE id=? AND media=0 AND colour IS NULL")?;
            for sample in batch {
                save.execute(params![sample.rgb.map_or(0, key), sample.id])?;
            }
            Ok(())
        })
    }

    /// Video art already contains its mean colour in the DC component of
    /// the BlurHash. Never open a movie or launch FFmpeg for a sort.
    pub fn video_colours(&self, library: Id) -> Request<usize> {
        self.exec_quiet(move |c| {
            let mut select = c.prepare_cached(
                "SELECT p.id, (SELECT blurhash FROM art WHERE item_id=p.video_item_id
                         AND kind IN ('backdrop','thumb','poster')
                         ORDER BY CASE kind WHEN 'backdrop' THEN 0 WHEN 'thumb' THEN 1 ELSE 2 END,
                                  pinned DESC,id DESC LIMIT 1)
                 FROM photo p WHERE p.library_id=? AND p.media=1 AND p.colour IS NULL AND p.taken IS NOT NULL
                 LIMIT 512",
            )?;
            let batch = select
                .query_map([library], |r| {
                    let hash: Option<String> = r.get(1)?;
                    Ok((
                        r.get::<_, Id>(0)?,
                        hash.as_deref().and_then(average).map_or(0, key),
                    ))
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            let mut save = c.prepare_cached("UPDATE photo SET colour=? WHERE id=?")?;
            for (id, colour) in &batch {
                save.execute(params![colour, id])?;
            }
            Ok(batch.len())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn colours_match_the_wall_and_round_trip_in_a_dc_hash() {
        let colours = [
            [255, 128, 0],
            [240, 242, 9],
            [0, 255, 0],
            [0, 0, 255],
            [255, 0, 0],
            [255; 3],
            [111; 3],
            [0; 3],
        ];
        let mut last = i64::MAX;
        for rgb in colours {
            let k = key(rgb);
            assert!(last > k && k > 0);
            last = k;
            assert_eq!(average(&placeholder(Some(k)).unwrap()), Some(rgb));
        }
        assert_eq!(placeholder(None), None);
        assert_eq!(placeholder(Some(0)), None);
        assert_eq!(average("short"), None);
        assert_eq!(average("00~~~~"), None);
    }
}
