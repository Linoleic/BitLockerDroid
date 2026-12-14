//! C ABI for synchronous, borrowed metadata buffers. See fve_abi.h.
#![no_std]
#![deny(unsafe_op_in_unsafe_fn)]

use fve_probe::{crc32, decode_header, record_size, validate_record, Error};

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    extern "C" {
        fn abort() -> !;
    }
    // SAFETY: libc abort never unwinds through C.
    unsafe { abort() }
}

#[repr(C)]
pub struct Header {
    regions: [u64; 3],
    sector_size: u16,
    needs_vista: u16,
    reserved: u32,
}
#[repr(C)]
pub struct Record {
    volume_size: u64,
    metadata_size: u32,
    next_counter: u32,
    version: u16,
    algorithm: u16,
    reserved: u32,
}
const _: [(); 32] = [(); core::mem::size_of::<Header>()];
const _: [(); 24] = [(); core::mem::size_of::<Record>()];

fn status(e: Error) -> i32 {
    match e {
        Error::HeaderRead => -11,
        Error::HeaderCheck => -12,
        Error::State => -14,
        Error::MetadataOffset => -20,
        Error::MetadataCheck => -21,
        Error::Version => -22,
        Error::Dataset => -25,
        Error::Algorithm => -41,
    }
}

// SAFETY contract for every entry below: caller supplies len readable bytes
// in a single live allocation, plus valid, non-aliasing output where required.
unsafe fn input<'a>(p: *const u8, len: usize) -> Option<&'a [u8]> {
    if p.is_null() || len > isize::MAX as usize {
        return None;
    }
    Some(unsafe { core::slice::from_raw_parts(p, len) })
}

#[no_mangle]
pub unsafe extern "C" fn bld_fve_decode_v1(p: *const u8, len: usize, out: *mut Header) -> i32 {
    let Some(data) = (unsafe { input(p, len) }) else {
        return -1;
    };
    if out.is_null() {
        return -1;
    }
    match decode_header(data) {
        Ok((h, vista)) => {
            unsafe {
                out.write(Header {
                    regions: h.regions,
                    sector_size: h.sector_size,
                    needs_vista: vista.into(),
                    reserved: 0,
                })
            };
            0
        }
        Err(e) => status(e),
    }
}

#[no_mangle]
pub unsafe extern "C" fn bld_fve_validate_v1(p: *const u8, len: usize, out: *mut Record) -> i32 {
    let Some(data) = (unsafe { input(p, len) }) else {
        return -1;
    };
    if out.is_null() {
        return -1;
    }
    // Sector size belongs to the volume header, not the record.
    match validate_record(data, 0) {
        Ok(m) => {
            unsafe {
                out.write(Record {
                    volume_size: m.volume_size,
                    metadata_size: m.metadata_size as u32,
                    next_counter: m.next_counter,
                    version: m.version,
                    algorithm: m.algorithm,
                    reserved: 0,
                })
            };
            0
        }
        Err(e) => status(e),
    }
}

#[no_mangle]
pub unsafe extern "C" fn bld_fve_size_v1(p: *const u8, len: usize) -> u32 {
    unsafe { input(p, len) }.and_then(record_size).unwrap_or(0) as u32
}

#[no_mangle]
pub unsafe extern "C" fn bld_fve_crc_v1(p: *const u8, len: usize, expected: u32) -> i32 {
    let Some(data) = (unsafe { input(p, len) }) else {
        return -1;
    };
    i32::from(crc32(data) == expected)
}
