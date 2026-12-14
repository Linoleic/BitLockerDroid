//! Benchmark-only bridge. No Android app or production FFI dependencies.
#![no_std]

use fve_probe::{parse, Error};

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    extern "C" {
        fn abort() -> !;
    }
    // SAFETY: Android libc provides abort. A panic must fail the whole run.
    unsafe { abort() }
}

/// # Safety
/// The caller supplies a non-null immutable static fixture of exactly len bytes.
#[no_mangle]
pub unsafe extern "C" fn rust_check_metadata(
    image: *const u8,
    len: usize,
    block: usize,
    copy: u32,
) -> i32 {
    // SAFETY: metadata_probe.c passes the generated array and its sizeof.
    let data = unsafe { core::slice::from_raw_parts(image, len) };
    let ok = match parse(data) {
        Err(Error::MetadataCheck) => copy == 0,
        Ok(m) => {
            copy != 0
                && m.sector_size == 512
                && m.metadata_size == block
                && m.volume_size == 1 << 30
                && m.algorithm == 0x8004
                && m.version == 2
                && m.next_counter == copy
        }
        _ => false,
    };
    i32::from(ok)
}
