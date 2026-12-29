"""Independent metadata checks for the small, single-extent NTFS test fixture."""
import re
import struct
import subprocess

CLUSTER = 4096
RECORD = 1024


def require(condition, message):
    if not condition:
        raise ValueError("Unexpected NTFS fixture: " + message)


def extents(seed, inode, attr, cluster):
    listing = subprocess.check_output(["ntfscluster", "-I", str(inode), seed],
                                      text=True, timeout=30)
    section = listing.split(f"0x{attr:x} - non-resident", 1)
    require(len(section) == 2, f"missing attribute {inode}:{attr:x}")
    runs = re.findall(r"^\s*(\d+)\s+(\d+)\s+(\d+)\s*$", section[1].split("0x")[0], re.M)
    next_vcn = 0
    for vcn, start, count in runs:
        require(int(vcn) == next_vcn and int(count) > 0, "missing run")
        next_vcn += int(count)
        yield int(start) * cluster, int(count) * cluster


def extent(seed, inode, attr, cluster=CLUSTER):
    runs = list(extents(seed, inode, attr, cluster))
    require(len(runs) == 1, f"unsupported layout for inode {inode}")
    return runs[0]


def record(f, offset, length, signature):
    f.seek(offset)
    buf = bytearray(f.read(length))
    require(len(buf) == length and buf[:4] == signature, f"record at {offset}")
    usa, count = struct.unpack_from("<HH", buf, 4)
    require(count == length // 512 + 1 and usa + count * 2 <= length, "fixup array")
    for i in range(1, count):
        end = i * 512
        require(buf[end-2:end] == buf[usa:usa+2], "sector fixup")
        buf[end-2:end] = buf[usa + 2*i:usa + 2*i + 2]
    return buf


def data_runs(rec):
    pos = struct.unpack_from("<H", rec, 20)[0]
    flags = None
    problems = []
    while pos + 24 <= len(rec):
        kind, length = struct.unpack_from("<II", rec, pos)
        require(24 <= length <= len(rec) - pos, "attribute length")
        if kind == 0x10:
            value = struct.unpack_from("<H", rec, pos + 20)[0]
            flags = struct.unpack_from("<I", rec, pos + value + 32)[0]
        if kind == 0x80 and not rec[pos + 9]:
            break
        pos += length
    else:
        raise ValueError("Missing unnamed $DATA")
    if not rec[pos + 8]:
        return struct.unpack_from("<I", rec, pos + 16)[0], set(), problems
    require(flags is not None, "missing standard information")
    if struct.unpack_from("<H", rec, pos + 12)[0] & 0x8000 and not flags & 0x200:
        problems.append("sparse-flag-mismatch")
    allocated, size, initialized = struct.unpack_from("<QQQ", rec, pos + 40)
    i = pos + struct.unpack_from("<H", rec, pos + 32)[0]
    end = pos + length
    clusters = set()
    lcn = mapped = 0
    while i < end and rec[i]:
        width, delta = rec[i] & 15, rec[i] >> 4
        i += 1
        require(1 <= width <= 8 and delta <= 8 and i + width + delta <= end, "run")
        n = int.from_bytes(rec[i:i+width], "little")
        require(0 < n <= 32768, "run length")
        i += width
        if delta:
            lcn += int.from_bytes(rec[i:i+delta], "little", signed=True)
            require(0 <= lcn and lcn + n <= 32768, "cluster address")
            run = range(lcn, lcn + n)
            if not clusters.isdisjoint(run):
                problems.append("duplicate-clusters")
            clusters.update(run)
        i += delta
        mapped += n
    require(i < end, "unterminated runlist")
    if initialized > size or size > allocated or allocated != mapped * CLUSTER:
        problems.append("invalid-mapping")
    return size, clusters, problems


def probe_keys(index):
    name = "probe.bin".encode("utf-16le")
    # Deletion can leave stale copies of moved keys in the unused tail.
    first, used = struct.unpack_from("<II", index, 24)
    pos, end = 24 + first, 24 + used
    require(40 <= pos < end <= len(index), "directory bounds")
    matches = []
    while True:
        require(pos + 16 <= end, "missing directory terminator")
        length, key_len, flags = struct.unpack_from("<HHH", index, pos + 8)
        require(16 <= length <= end - pos and key_len <= length - 16, "entry bounds")
        if flags & 2:
            require(pos + length == end, "directory terminator")
            break
        key = pos + 16
        require(key_len >= 66, "short directory key")
        size_bytes = 2 * index[key + 64]
        require(66 + size_bytes <= key_len, "directory name bounds")
        if index[key + 66:key + 66 + size_bytes] == name:
            matches.append(key)
        pos += length
    return matches


class NtfsFixture:
    def __init__(self, seed):
        info = subprocess.check_output(["ntfsinfo", "-F", "/probe.bin", seed],
                                       text=True, timeout=30)
        self.inode = int(re.search(r"Dumping Inode (\d+)", info).group(1))
        base, span = extent(seed, 0, 0x80)
        require((self.inode + 1) * RECORD <= span, "fragmented MFT")
        self.target = base + self.inode * RECORD
        self.bitmap, length = extent(seed, 6, 0x80)
        require(length == CLUSTER, "bitmap size")
        self.index, length = extent(seed, 5, 0xa0)
        require(length == CLUSTER, "directory index size")
        with seed.open("rb") as f:
            size, clusters, invalid = data_runs(record(f, self.target, RECORD, b"FILE"))
            require(size == 8192 and len(clusters) == 2 and not invalid, "seed data")
            self.fixed = self.allocated(f) - clusters
        require(not self.check(seed), "unclean seed")

    def journal_layout(self):
        return f"{self.bitmap},{self.target},{self.index},{self.inode}"

    def allocated(self, f):
        f.seek(self.bitmap)
        bits = f.read(CLUSTER)
        require(len(bits) == CLUSTER, "short bitmap")
        return {i * 8 + bit for i, byte in enumerate(bits)
                if byte for bit in range(8) if byte & (1 << bit)}

    def check(self, image):
        with image.open("rb") as f:
            size, clusters, problems = data_runs(record(f, self.target, RECORD, b"FILE"))
            allocated = self.allocated(f)
            index = record(f, self.index, CLUSTER, b"INDX")
        matches = probe_keys(index)
        require(len(matches) == 1, "directory entry")
        key = matches[0]
        ref = struct.unpack_from("<Q", index, key - 16)[0] & ((1 << 48) - 1)
        require(ref == self.inode, "directory reference")
        indexed = struct.unpack_from("<Q", index, key + 48)[0]
        if indexed != size:
            problems.append(f"index-size={indexed}/{size}")
        if self.fixed & clusters:
            problems.append("overlapping-clusters")
        expected = self.fixed | clusters
        if allocated - expected:
            problems.append(f"unreferenced={len(allocated - expected)}")
        if expected - allocated:
            problems.append(f"marked-free={len(expected - allocated)}")
        return problems


def unexpected_tail(data, expected):
    if not data or expected.startswith(data):
        return []
    problems = []
    for byte, label in ((b"\xa5", "stale-tail"), (b"\0", "zero-tail")):
        start = len(data.rstrip(byte))
        if start < len(data) and data[start:] != expected[start:len(data)]:
            problems.append(f"{label}={len(data) - start}")
    return problems
