import Foundation
#if canImport(Compression)
import Compression
#endif

/// Minimal reader for the .zip container inside an .xlsx file. Reads the central directory, then inflates
/// entries on demand. No third-party code; inflation uses the system Compression framework.
struct ZipReader {
    struct Entry {
        let method: UInt16
        let compressedSize: Int
        let uncompressedSize: Int
        let localOffset: Int
    }

    private let data: Data
    private let entries: [String: Entry]

    /// Refuse anything that would inflate past this, so a hostile file can't exhaust memory.
    private static let maxEntryBytes = 128 * 1024 * 1024

    init(_ input: Data) throws {
        let d = Data(input) // re-base indices at 0
        self.data = d
        let n = d.count
        guard n >= 22 else { throw SpreadsheetError.unreadable("not a zip file") }

        // End of central directory record: 50 4B 05 06, searched backwards.
        var eocd = -1
        var i = n - 22
        let lowest = max(0, n - 22 - 65535)
        while i >= lowest {
            if d[i] == 0x50 && d[i + 1] == 0x4B && d[i + 2] == 0x05 && d[i + 3] == 0x06 { eocd = i; break }
            i -= 1
        }
        guard eocd >= 0 else { throw SpreadsheetError.unreadable("zip directory not found") }

        func u16(_ o: Int) -> Int { Int(d[o]) | (Int(d[o + 1]) << 8) }
        func u32(_ o: Int) -> Int { u16(o) | (u16(o + 2) << 16) }

        let count = u16(eocd + 10)
        var off = u32(eocd + 16)
        var map: [String: Entry] = [:]
        for _ in 0..<count {
            guard off + 46 <= n, u32(off) == 0x02014b50 else { throw SpreadsheetError.unreadable("bad zip directory") }
            let method = UInt16(u16(off + 10))
            let csize = u32(off + 20), usize = u32(off + 24)
            let nlen = u16(off + 28), elen = u16(off + 30), clen = u16(off + 32)
            let lho = u32(off + 42)
            guard off + 46 + nlen <= n else { throw SpreadsheetError.unreadable("bad zip directory") }
            let name = String(decoding: d[(off + 46)..<(off + 46 + nlen)], as: UTF8.self)
            map[name] = Entry(method: method, compressedSize: csize, uncompressedSize: usize, localOffset: lho)
            off += 46 + nlen + elen + clen
        }
        self.entries = map
    }

    var names: [String] { Array(entries.keys) }

    func read(_ name: String) throws -> Data? {
        guard let e = entries[name] else { return nil }
        let d = data
        func u16(_ o: Int) -> Int { Int(d[o]) | (Int(d[o + 1]) << 8) }
        func u32(_ o: Int) -> Int { u16(o) | (u16(o + 2) << 16) }

        let lho = e.localOffset
        guard lho + 30 <= d.count, u32(lho) == 0x04034b50 else { throw SpreadsheetError.unreadable("bad zip entry") }
        let start = lho + 30 + u16(lho + 26) + u16(lho + 28)
        guard start >= 0, start + e.compressedSize <= d.count else { throw SpreadsheetError.unreadable("truncated zip entry") }
        let raw = d[start..<(start + e.compressedSize)]
        if e.method == 0 { return Data(raw) }
        guard e.method == 8 else { throw SpreadsheetError.unreadable("unsupported zip compression") }
        if e.uncompressedSize == 0 { return Data() }
        guard e.uncompressedSize <= ZipReader.maxEntryBytes else { throw SpreadsheetError.unreadable("zip entry too large") }

        #if canImport(Compression)
        var out = Data(count: e.uncompressedSize)
        let size = e.uncompressedSize
        let written: Int = out.withUnsafeMutableBytes { (dst: UnsafeMutableRawBufferPointer) -> Int in
            Data(raw).withUnsafeBytes { (src: UnsafeRawBufferPointer) -> Int in
                guard let dp = dst.bindMemory(to: UInt8.self).baseAddress,
                      let sp = src.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                return compression_decode_buffer(dp, size, sp, src.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard written == size else { throw SpreadsheetError.unreadable("could not unpack spreadsheet") }
        return out
        #else
        throw SpreadsheetError.unreadable("xlsx needs the Compression framework (Apple platforms)")
        #endif
    }
}
