//! Read-only FVE decoding for borrowed buffers and synthetic images.
//! Based on dislocker's metadata format and the project's C parser (GPL-2.0).
#![no_std]

#[derive(Debug, PartialEq, Eq)]
pub enum Error {
    HeaderRead,
    HeaderCheck,
    MetadataOffset,
    MetadataCheck,
    Version,
    State,
    Dataset,
    Algorithm,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Header {
    pub sector_size: u16,
    pub regions: [u64; 3],
}

#[derive(Debug, PartialEq, Eq)]
pub struct Metadata {
    pub sector_size: u16,
    pub algorithm: u16,
    pub volume_size: u64,
    pub metadata_size: usize,
    pub version: u16,
    pub next_counter: u32,
}

const SIGNATURE: &[u8; 8] = b"-FVE-FS-";
const INFO_SIZE: usize = 0x70;
const DATASET: usize = 0x40;

fn bytes<const N: usize>(data: &[u8], pos: usize) -> Option<[u8; N]> {
    data.get(pos..)?.get(..N)?.try_into().ok()
}

fn at(image: &[u8], offset: u64) -> Option<&[u8]> {
    image.get(usize::try_from(offset).ok()?..)
}

/// Vista needs a second read at regions[0] before the last two offsets are known.
pub fn decode_header(image: &[u8]) -> Result<(Header, bool), Error> {
    let h = image.get(..512).ok_or(Error::HeaderRead)?;
    let sector_size = match u16::from_le_bytes([h[11], h[12]]) {
        0 => 512,
        n @ (512 | 1024 | 2048 | 4096) => n,
        _ => return Err(Error::HeaderCheck),
    };
    let field = |data: &[u8], pos| {
        bytes(data, pos)
            .map(u64::from_le_bytes)
            .ok_or(Error::MetadataOffset)
    };
    let regions = |pos| Ok([field(h, pos)?, field(h, pos + 8)?, field(h, pos + 16)?]);
    let regions = match &h[3..11] {
        b"MSWIN4.1" => regions(0x1b8)?,
        sig if sig == SIGNATURE => {
            let offsets = regions(0xb0)?;
            if matches!(offsets[0], 0 | u64::MAX) {
                let cluster = u64::from(h[13]) * u64::from(sector_size);
                let first = field(h, 0x38)?
                    .checked_mul(cluster)
                    .filter(|&pos| pos != 0 && pos <= i64::MAX as u64)
                    .ok_or(Error::MetadataOffset)?;
                return Ok((
                    Header {
                        sector_size,
                        regions: [first, 0, 0],
                    },
                    true,
                ));
            } else {
                offsets
            }
        }
        _ => return Err(Error::HeaderCheck),
    };
    Ok((
        Header {
            sector_size,
            regions,
        },
        false,
    ))
}

pub fn header(image: &[u8]) -> Result<Header, Error> {
    let (mut result, vista) = decode_header(image)?;
    if vista {
        let info = at(image, result.regions[0])
            .and_then(|s| s.get(..INFO_SIZE))
            .ok_or(Error::MetadataOffset)?;
        for i in 1..3 {
            result.regions[i] =
                u64::from_le_bytes(bytes(info, 0x20 + i * 8).ok_or(Error::MetadataOffset)?);
        }
    }
    Ok(result)
}

const CRC_TABLE: [u32; 256] = {
    let mut t = [0; 256];
    let mut i = 0;
    while i < 256 {
        let mut v = i as u32;
        let mut bit = 0;
        while bit < 8 {
            v = (v >> 1) ^ if v & 1 != 0 { 0xedb88320 } else { 0 };
            bit += 1;
        }
        t[i] = v;
        i += 1;
    }
    t
};

pub fn crc32(data: &[u8]) -> u32 {
    !data.iter().fold(u32::MAX, |crc, &b| {
        (crc >> 8) ^ CRC_TABLE[usize::from(crc as u8 ^ b)]
    })
}

pub fn record_size(data: &[u8]) -> Option<usize> {
    let declared = usize::from(u16::from_le_bytes(bytes(data, 8)?));
    let version = u16::from_le_bytes(bytes(data, 10)?);
    Some(if version == 2 {
        declared * 16
    } else {
        declared
    })
}

fn record(data: &[u8]) -> Option<&[u8]> {
    if !data.starts_with(SIGNATURE) {
        return None;
    }
    let size = record_size(data)?;
    if size <= INFO_SIZE {
        return None;
    }
    let body = data.get(..size)?;
    let expected = u32::from_le_bytes(bytes(data, size + 4)?);
    (crc32(body) == expected).then_some(body)
}

pub fn parse(image: &[u8]) -> Result<Metadata, Error> {
    let h = header(image)?;
    // Only structural read and CRC failures advance to another copy.
    let body = h
        .regions
        .into_iter()
        .find_map(|pos| record(at(image, pos)?))
        .ok_or(Error::MetadataCheck)?;
    validate_record(body, h.sector_size)
}

pub fn validate_record(body: &[u8], sector_size: u16) -> Result<Metadata, Error> {
    if body.len() <= INFO_SIZE
        || record_size(body) != Some(body.len())
        || !body.starts_with(SIGNATURE)
    {
        return Err(Error::MetadataCheck);
    }
    let word = |pos| {
        bytes(body, pos)
            .map(u16::from_le_bytes)
            .ok_or(Error::MetadataCheck)
    };
    let version = word(10)?;
    if !matches!(version, 1 | 2) {
        return Err(Error::Version);
    }
    if word(12)? != 4 {
        return Err(Error::State);
    }
    let field = |pos| {
        bytes(body, DATASET + pos)
            .map(u32::from_le_bytes)
            .ok_or(Error::Dataset)
    };
    let size = field(0)?;
    let header_size = field(8)?;
    if header_size < 0x30
        || size.saturating_sub(header_size) < 8
        || size > field(12)?
        || size as usize > body.len() - DATASET
    {
        return Err(Error::Dataset);
    }
    let algorithm = word(DATASET + 0x24)?;
    if !(0x8000..=0x8005).contains(&algorithm) {
        return Err(Error::Algorithm);
    }
    Ok(Metadata {
        sector_size,
        algorithm,
        volume_size: u64::from_le_bytes(bytes(body, 16).ok_or(Error::MetadataCheck)?),
        metadata_size: body.len(),
        version,
        next_counter: field(0x20)?,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crc_reference() {
        assert_eq!(crc32(b"123456789"), 0xcbf43926);
    }

    #[test]
    fn vista_overflow() {
        let mut image = [0u8; 512];
        image[3..11].copy_from_slice(SIGNATURE);
        image[13] = 8;
        for cluster in [1u64 << 51, u64::MAX] {
            image[0x38..0x40].copy_from_slice(&cluster.to_le_bytes());
            assert_eq!(header(&image), Err(Error::MetadataOffset));
        }
    }

    #[test]
    fn valid_crc_does_not_allow_skipping_an_unsafe_state() {
        let mut image = [0u8; 1024];
        image[3..11].copy_from_slice(SIGNATURE);
        image[0xb0..0xb8].copy_from_slice(&512u64.to_le_bytes());
        image[0xb8..0xc0].copy_from_slice(&768u64.to_le_bytes());
        for pos in [512, 768] {
            let r = &mut image[pos..pos + 136];
            r[..8].copy_from_slice(SIGNATURE);
            r[8] = 8;
            r[10] = 2;
            r[12] = if pos == 512 { 3 } else { 4 };
            r[0x40] = 64;
            r[0x48] = 48;
            r[0x4c] = 64;
            r[0x64..0x66].copy_from_slice(&0x8004u16.to_le_bytes());
            let crc = crc32(&r[..128]);
            r[132..].copy_from_slice(&crc.to_le_bytes());
        }
        assert_eq!(parse(&image), Err(Error::State));
        image[512 + 132] ^= 1;
        for end in 0..768 + 136 {
            assert!(parse(&image[..end]).is_err());
        }
        assert_eq!(parse(&image).unwrap().algorithm, 0x8004);
    }
}
