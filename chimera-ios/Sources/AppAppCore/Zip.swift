import Compression
import Foundation

/// Minimal ZIP support (stored and deflated entries, no ZIP64, no encryption), enough to read every
/// archive Android's `ZipOutputStream`, macOS Archive Utility and GitHub produce for subapps, and
/// to write archives that Android's `ZipInputStream`/`ZipFile` read back. Apple ships no public ZIP
/// API on iOS, and the Compression framework's `COMPRESSION_ZLIB` is raw DEFLATE (RFC 1951).
public enum ZipError: Error, Equatable, CustomStringConvertible {
    case malformed(String)
    case unsupported(String)
    case limit(String)
    case unsafePath(String)

    public var description: String {
        switch self {
        case .malformed(let m): return "Malformed ZIP: \(m)"
        case .unsupported(let m): return "Unsupported ZIP: \(m)"
        case .limit(let m): return m
        case .unsafePath(let p): return "Unsafe ZIP path: \(p)"
        }
    }
}

public struct ZipEntry: Equatable {
    public let name: String
    public let method: UInt16
    public let crc32: UInt32
    public let compressedSize: Int
    public let uncompressedSize: Int
    public let localHeaderOffset: Int
    public let flags: UInt16
    public var isDirectory: Bool { name.hasSuffix("/") }
}

public struct ZipReader {
    public let data: Data
    public let entries: [ZipEntry]

    public init(url: URL) throws {
        try self.init(data: Data(contentsOf: url, options: .alwaysMapped))
    }

    public init(data: Data) throws {
        self.data = data
        self.entries = try Self.readCentralDirectory(data)
    }

    public func entry(named name: String) -> ZipEntry? { entries.first { $0.name == name } }

    /// Inflates one entry, refusing more than `limit` bytes and verifying the CRC.
    public func extract(_ entry: ZipEntry, limit: Int = .max) throws -> Data {
        let offset = entry.localHeaderOffset
        guard offset + 30 <= data.count, data.u32(offset) == 0x04034b50 else { throw ZipError.malformed("bad local header") }
        let nameLength = Int(data.u16(offset + 26)), extraLength = Int(data.u16(offset + 28))
        let start = offset + 30 + nameLength + extraLength
        guard start + entry.compressedSize <= data.count else { throw ZipError.malformed("truncated entry \(entry.name)") }
        if entry.uncompressedSize > limit { throw ZipError.limit("ZIP exceeds size limit") }
        let compressed = data.subdata(in: start..<(start + entry.compressedSize))
        let output: Data
        switch entry.method {
        case 0: output = compressed
        case 8: output = try Deflate.inflate(compressed, expected: entry.uncompressedSize, limit: limit)
        default: throw ZipError.unsupported("compression method \(entry.method)")
        }
        guard output.count == entry.uncompressedSize else { throw ZipError.malformed("size mismatch in \(entry.name)") }
        guard CRC32.checksum(output) == entry.crc32 else { throw ZipError.malformed("checksum mismatch in \(entry.name)") }
        return output
    }

    static func readCentralDirectory(_ data: Data) throws -> [ZipEntry] {
        guard data.count >= 22 else { throw ZipError.malformed("too small") }
        let lowest = max(0, data.count - 22 - 65_535)
        var eocd = -1
        var position = data.count - 22
        while position >= lowest {
            if data.u32(position) == 0x06054b50 { eocd = position; break }
            position -= 1
        }
        guard eocd >= 0 else { throw ZipError.malformed("no end of central directory") }
        let count = Int(data.u16(eocd + 10))
        let size = Int(data.u32(eocd + 12))
        let offset = Int(data.u32(eocd + 16))
        if count == 0xFFFF || size == 0xFFFF_FFFF || offset == 0xFFFF_FFFF { throw ZipError.unsupported("ZIP64") }
        guard offset + size <= data.count else { throw ZipError.malformed("central directory out of range") }
        var entries: [ZipEntry] = []
        var cursor = offset
        for _ in 0..<count {
            guard cursor + 46 <= data.count, data.u32(cursor) == 0x02014b50 else { throw ZipError.malformed("bad central header") }
            let flags = data.u16(cursor + 8)
            let method = data.u16(cursor + 10)
            let crc = data.u32(cursor + 16)
            let compressed = Int(data.u32(cursor + 20))
            let uncompressed = Int(data.u32(cursor + 24))
            let nameLength = Int(data.u16(cursor + 28))
            let extraLength = Int(data.u16(cursor + 30))
            let commentLength = Int(data.u16(cursor + 32))
            let local = Int(data.u32(cursor + 42))
            guard cursor + 46 + nameLength <= data.count else { throw ZipError.malformed("truncated name") }
            if flags & 0x1 != 0 { throw ZipError.unsupported("encrypted entries") }
            if compressed == 0xFFFF_FFFF || uncompressed == 0xFFFF_FFFF || local == 0xFFFF_FFFF { throw ZipError.unsupported("ZIP64") }
            let nameData = data.subdata(in: (cursor + 46)..<(cursor + 46 + nameLength))
            // Bit 11 marks UTF-8; Java writes UTF-8 names either way, so decode UTF-8 first.
            let name = String(data: nameData, encoding: .utf8) ?? String(data: nameData, encoding: .isoLatin1) ?? ""
            entries.append(ZipEntry(name: name, method: method, crc32: crc, compressedSize: compressed,
                                    uncompressedSize: uncompressed, localHeaderOffset: local, flags: flags))
            cursor += 46 + nameLength + extraLength + commentLength
        }
        return entries
    }
}

/// Streams entries to a file so large backups never sit in memory as one archive.
public final class ZipWriter {
    private let handle: FileHandle
    private var central = Data()
    private var count = 0
    private var offset = 0
    private var names = Set<String>()

    public init(url: URL) throws {
        FileManager.default.createFile(atPath: url.path, contents: nil)
        handle = try FileHandle(forWritingTo: url)
        try handle.truncate(atOffset: 0)
    }

    public func add(name: String, data: Data, modified: Date = Date()) throws {
        guard names.insert(name).inserted else { throw ZipError.malformed("duplicate entry \(name)") }
        let crc = CRC32.checksum(data)
        var method: UInt16 = 0
        var body = data
        if data.count > 64, let deflated = Deflate.deflate(data), deflated.count < data.count {
            method = 8
            body = deflated
        }
        guard body.count < 0xFFFF_FFFF, data.count < 0xFFFF_FFFF, offset < 0xFFFF_FFFF, count < 0xFFFF else {
            throw ZipError.unsupported("archive too large without ZIP64")
        }
        let nameData = Data(name.utf8)
        let (time, date) = Self.dosTimestamp(modified)
        let flags: UInt16 = 0x0800 // UTF-8 names
        var local = Data()
        local.append32(0x04034b50); local.append16(20); local.append16(flags); local.append16(method)
        local.append16(time); local.append16(date); local.append32(crc)
        local.append32(UInt32(body.count)); local.append32(UInt32(data.count))
        local.append16(UInt16(nameData.count)); local.append16(0)
        local.append(nameData)
        try handle.write(contentsOf: local)
        try handle.write(contentsOf: body)

        central.append32(0x02014b50); central.append16(0x031E); central.append16(20); central.append16(flags)
        central.append16(method); central.append16(time); central.append16(date); central.append32(crc)
        central.append32(UInt32(body.count)); central.append32(UInt32(data.count))
        central.append16(UInt16(nameData.count)); central.append16(0); central.append16(0)
        central.append16(0); central.append16(0)
        central.append32(name.hasSuffix("/") ? 0o40755 << 16 : 0o100644 << 16)
        central.append32(UInt32(offset))
        central.append(nameData)
        offset += local.count + body.count
        count += 1
    }

    public func finish() throws {
        var end = Data()
        end.append32(0x06054b50); end.append16(0); end.append16(0)
        end.append16(UInt16(count)); end.append16(UInt16(count))
        end.append32(UInt32(central.count)); end.append32(UInt32(offset)); end.append16(0)
        try handle.write(contentsOf: central)
        try handle.write(contentsOf: end)
        try handle.synchronize()
        try handle.close()
    }

    static func dosTimestamp(_ date: Date) -> (UInt16, UInt16) {
        let calendar = Calendar(identifier: .gregorian)
        let c = calendar.dateComponents(in: TimeZone.current, from: date)
        let year = max(1980, c.year ?? 1980)
        let time = UInt16(((c.hour ?? 0) << 11) | ((c.minute ?? 0) << 5) | ((c.second ?? 0) / 2))
        let day = UInt16(((year - 1980) << 9) | ((c.month ?? 1) << 5) | (c.day ?? 1))
        return (time, day)
    }
}

enum Deflate {
    static func deflate(_ data: Data) -> Data? {
        if data.isEmpty { return nil }
        return process(data, operation: COMPRESSION_STREAM_ENCODE, limit: data.count + data.count / 2 + 1024)
    }

    static func inflate(_ data: Data, expected: Int, limit: Int) throws -> Data {
        if expected == 0 && data.count <= 2 { return Data() }
        guard let output = process(data, operation: COMPRESSION_STREAM_DECODE, limit: min(limit, max(expected, 0)) ) else {
            throw ZipError.malformed("could not inflate entry")
        }
        return output
    }

    /// Runs a raw DEFLATE stream, failing once more than `limit` bytes would be produced.
    private static func process(_ input: Data, operation: compression_stream_operation, limit: Int) -> Data? {
        var stream = compression_stream(dst_ptr: UnsafeMutablePointer<UInt8>(bitPattern: 1)!, dst_size: 0,
                                        src_ptr: UnsafePointer<UInt8>(bitPattern: 1)!, src_size: 0, state: nil)
        guard compression_stream_init(&stream, operation, COMPRESSION_ZLIB) == COMPRESSION_STATUS_OK else { return nil }
        defer { compression_stream_destroy(&stream) }
        let chunk = 64 * 1024
        let buffer = UnsafeMutablePointer<UInt8>.allocate(capacity: chunk)
        defer { buffer.deallocate() }
        var output = Data()
        return input.withUnsafeBytes { (raw: UnsafeRawBufferPointer) -> Data? in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress ?? UnsafePointer<UInt8>(bitPattern: 1) else { return nil }
            stream.src_ptr = base
            stream.src_size = input.count
            while true {
                stream.dst_ptr = buffer
                stream.dst_size = chunk
                let status = compression_stream_process(&stream, Int32(COMPRESSION_STREAM_FINALIZE.rawValue))
                let produced = chunk - stream.dst_size
                if produced > 0 {
                    if output.count + produced > limit { return nil }
                    output.append(buffer, count: produced)
                }
                switch status {
                case COMPRESSION_STATUS_END: return output
                case COMPRESSION_STATUS_OK:
                    if produced == 0 && stream.src_size == 0 && operation == COMPRESSION_STREAM_DECODE { return output }
                    continue
                default: return nil
                }
            }
        }
    }
}

public enum CRC32 {
    private static let table: [UInt32] = (0..<256).map { index -> UInt32 in
        var value = UInt32(index)
        for _ in 0..<8 { value = (value & 1) != 0 ? 0xEDB8_8320 ^ (value >> 1) : value >> 1 }
        return value
    }

    public static func checksum(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        data.withUnsafeBytes { raw in
            for byte in raw { crc = table[Int((crc ^ UInt32(byte)) & 0xFF)] ^ (crc >> 8) }
        }
        return crc ^ 0xFFFF_FFFF
    }
}

extension Data {
    func u16(_ offset: Int) -> UInt16 {
        UInt16(self[startIndex + offset]) | (UInt16(self[startIndex + offset + 1]) << 8)
    }

    func u32(_ offset: Int) -> UInt32 {
        UInt32(u16(offset)) | (UInt32(u16(offset + 2)) << 16)
    }

    mutating func append16(_ value: UInt16) { append(UInt8(value & 0xFF)); append(UInt8(value >> 8)) }
    mutating func append32(_ value: UInt32) { append16(UInt16(value & 0xFFFF)); append16(UInt16(value >> 16)) }
}
