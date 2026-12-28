import Foundation

/// Reads the files of a zip archive that is all in memory.
public struct Zip {
    public struct Entry {
        public let name: String
        public let size: Int
        let method: Int
        let packed: Int
        let header: Int
    }

    public let entries: [Entry]
    private let bytes: [UInt8]

    public init(_ bytes: [UInt8]) throws {
        self.bytes = bytes
        let broken = Trouble("The file is damaged")
        // The directory's end is the last thing in the file, before a comment.
        var end = bytes.count - 22
        let last = max(0, bytes.count - 22 - 65535)
        while end >= last, !(end >= 0 && bytes[end] == 0x50 && bytes[end + 1] == 0x4b && bytes[end + 2] == 5 && bytes[end + 3] == 6) { end -= 1 }
        guard end >= last, end >= 0 else { throw broken }
        func n(_ at: Int, _ width: Int) throws -> Int {
            guard at >= 0, at + width <= bytes.count else { throw broken }
            return (0..<width).reduce(0) { $0 | Int(bytes[at + $1]) << (8 * $1) }
        }
        var at = try n(end + 16, 4)
        var found: [Entry] = []
        for _ in 0..<(try n(end + 10, 2)) {
            guard try n(at, 4) == 0x02014b50 else { throw broken }
            let name = try n(at + 28, 2), extra = try n(at + 30, 2), comment = try n(at + 32, 2)
            guard at + 46 + name <= bytes.count else { throw broken }
            found.append(Entry(name: String(decoding: bytes[(at + 46)..<(at + 46 + name)], as: UTF8.self), size: try n(at + 24, 4),
                               method: try n(at + 10, 2), packed: try n(at + 20, 4), header: try n(at + 42, 4)))
            at += 46 + name + extra + comment
        }
        entries = found
    }

    public func read(_ e: Entry) throws -> Data {
        let broken = Trouble("The file is damaged")
        let h = e.header
        guard h >= 0, h + 30 <= bytes.count, bytes[h] == 0x50, bytes[h + 1] == 0x4b else { throw broken }
        let start = h + 30 + Int(bytes[h + 26]) + Int(bytes[h + 27]) << 8 + Int(bytes[h + 28]) + Int(bytes[h + 29]) << 8
        guard start <= bytes.count, e.packed <= bytes.count - start else { throw broken }
        switch e.method {
        case 0: return Data(bytes[start..<(start + e.packed)])
        case 8:
            let out = try Inflate.bytes(bytes, from: start, to: start + e.packed, expecting: e.size)
            guard out.count == e.size else { throw broken }
            return Data(out)
        default: throw Trouble("The file is packed in a way this app can't read")
        }
    }
}

/// RFC 1951.
enum Inflate {
    private struct Table {
        /// Symbols by code, looked up 15 bits at a time: symbol << 4 | length.
        var fast = [UInt16](repeating: 0, count: 1 << 15)

        init(_ lengths: ArraySlice<UInt8>) {
            var count = [Int](repeating: 0, count: 16)
            for l in lengths { count[Int(l)] += 1 }
            count[0] = 0
            var code = 0
            var next = [Int](repeating: 0, count: 16)
            for l in 1...15 { code = (code + count[l - 1]) << 1; next[l] = code }
            for (symbol, l) in lengths.enumerated() where l > 0 {
                let length = Int(l), c = next[length]
                next[length] += 1
                if c >= 1 << length { continue }
                var reversed = 0
                for b in 0..<length where c >> b & 1 == 1 { reversed |= 1 << (length - 1 - b) }
                let value = UInt16(symbol << 4 | length)
                var i = reversed
                while i < 1 << 15 { fast[i] = value; i += 1 << length }
            }
        }
    }

    private static let lengthBase = [3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258]
    private static let lengthExtra = [0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0]
    private static let distanceBase = [1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577]
    private static let distanceExtra = [0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13]
    private static let order = [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15]
    private static let fixed = (
        Table(([UInt8](repeating: 8, count: 144) + [UInt8](repeating: 9, count: 112) + [UInt8](repeating: 7, count: 24) + [UInt8](repeating: 8, count: 8))[...]),
        Table([UInt8](repeating: 5, count: 30)[...]))

    static func bytes(_ input: [UInt8], from: Int, to: Int, expecting: Int) throws -> [UInt8] {
        let broken = Trouble("The file is damaged")
        var out = [UInt8]()
        out.reserveCapacity(min(expecting, 1 << 26))
        try input.withUnsafeBufferPointer { p in
            var at = from, hold = 0, have = 0
            func need(_ n: Int) throws {
                while have < n {
                    // Past the end come zeros: a table looks 15 bits ahead. Two bytes too many is damage.
                    if at > to + 2 { throw broken }
                    hold |= (at < to ? Int(p[at]) : 0) << have
                    at += 1
                    have += 8
                }
            }
            func bits(_ n: Int) throws -> Int {
                if n == 0 { return 0 }
                try need(n)
                let v = hold & (1 << n - 1)
                hold >>= n
                have -= n
                return v
            }
            func symbol(_ t: Table) throws -> Int {
                try need(15)
                let v = Int(t.fast[hold & 0x7fff]), n = v & 15
                if n == 0 { throw broken }
                hold >>= n
                have -= n
                return v >> 4
            }
            var last = false
            while !last {
                last = try bits(1) == 1
                let kind = try bits(2)
                if kind == 0 {
                    _ = try bits(have & 7)
                    let n = try bits(16)
                    guard try bits(16) == n ^ 0xffff else { throw broken }
                    for _ in 0..<n { out.append(UInt8(try bits(8))) }
                    if out.count > expecting { throw broken }
                    continue
                }
                var tables = fixed
                if kind == 2 {
                    let literals = try bits(5) + 257, distances = try bits(5) + 1, codes = try bits(4) + 4
                    var l = [UInt8](repeating: 0, count: 19)
                    for i in 0..<codes { l[order[i]] = UInt8(try bits(3)) }
                    let t = Table(l[...])
                    var lengths = [UInt8]()
                    while lengths.count < literals + distances {
                        let s = try symbol(t)
                        switch s {
                        case 16:
                            guard let before = lengths.last else { throw broken }
                            lengths += [UInt8](repeating: before, count: 3 + (try bits(2)))
                        case 17: lengths += [UInt8](repeating: 0, count: 3 + (try bits(3)))
                        case 18: lengths += [UInt8](repeating: 0, count: 11 + (try bits(7)))
                        default: lengths.append(UInt8(s))
                        }
                    }
                    if lengths.count != literals + distances { throw broken }
                    tables = (Table(lengths[..<literals]), Table(lengths[literals...]))
                } else if kind == 3 { throw broken }
                while true {
                    let s = try symbol(tables.0)
                    if s == 256 { break }
                    if s < 256 { out.append(UInt8(s)); if out.count > expecting { throw broken }; continue }
                    guard s - 257 < lengthBase.count else { throw broken }
                    let n = lengthBase[s - 257] + (try bits(lengthExtra[s - 257]))
                    let d = try symbol(tables.1)
                    guard d < distanceBase.count else { throw broken }
                    let back = distanceBase[d] + (try bits(distanceExtra[d]))
                    guard back <= out.count, out.count + n <= expecting else { throw broken }
                    let begin = out.count - back
                    for i in 0..<n { out.append(out[begin + i]) }
                }
            }
        }
        return out
    }
}
