namespace PersonalServer.Core.Qr;

/// <summary>
/// A QR code encoder for the pairing code: byte mode, error correction level M, versions 1–40, mask chosen by the standard's penalty rules. Self-contained so the
/// pairing screen needs no extra package. Verified in the tests against a reference encoder (identical modules for every mask) and by decoding the rendered image.
/// </summary>
public static class QrEncoder
{
    // Level M (format bits 0). Index = version (0 unused).
    private static readonly int[] EccPerBlock = { -1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28 };
    private static readonly int[] NumBlocks = { -1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49 };

    public sealed class Code
    {
        public int Version { get; init; }
        public int Mask { get; init; }
        public int Size { get; init; }
        public bool[,] Modules { get; init; } = null!;
        public bool this[int x, int y] => Modules[y, x];
    }

    /// <summary>The largest payload in bytes a code can hold (version 40, level M).</summary>
    public const int MaxBytes = 2331;

    public static Code Encode(byte[] data, int? forcedMask = null, int minVersion = 1)
    {
        int version = minVersion;
        for (; ; version++)
        {
            if (version > 40) throw new ArgumentException("The data is too long for a QR code", nameof(data));
            int cap = DataCodewords(version) * 8, need = 4 + (version <= 9 ? 8 : 16) + data.Length * 8;
            if (need <= cap) break;
        }
        var bits = new List<bool>();
        void Put(int val, int len) { for (int i = len - 1; i >= 0; i--) bits.Add(((val >> i) & 1) != 0); }
        Put(0b0100, 4); Put(data.Length, version <= 9 ? 8 : 16);
        foreach (var b in data) Put(b, 8);
        int capacity = DataCodewords(version) * 8;
        Put(0, Math.Min(4, capacity - bits.Count));
        Put(0, (8 - bits.Count % 8) % 8);
        for (int pad = 0xEC; bits.Count < capacity; pad ^= 0xEC ^ 0x11) Put(pad, 8);
        var codewords = new byte[bits.Count / 8];
        for (int i = 0; i < bits.Count; i++) if (bits[i]) codewords[i >> 3] |= (byte)(0x80 >> (i & 7));

        var all = AddEccAndInterleave(codewords, version);
        int size = version * 4 + 17;
        var modules = new bool[size, size]; var isFunction = new bool[size, size];
        DrawFunctionPatterns(modules, isFunction, version);
        DrawCodewords(modules, isFunction, all, size);

        int best = forcedMask ?? 0; long bestPenalty = long.MaxValue;
        if (forcedMask is null)
        {
            for (int m = 0; m < 8; m++)
            {
                ApplyMask(modules, isFunction, m); DrawFormatBits(modules, isFunction, m);
                var p = Penalty(modules);
                if (p < bestPenalty) { bestPenalty = p; best = m; }
                ApplyMask(modules, isFunction, m);                          // undo (xor again)
            }
        }
        ApplyMask(modules, isFunction, best); DrawFormatBits(modules, isFunction, best);
        return new Code { Version = version, Mask = best, Size = size, Modules = modules };
    }

    // ---- Capacity ---------------------------------------------------------------------------------------------------------

    private static int RawModules(int ver)
    {
        int result = (16 * ver + 128) * ver + 64;
        if (ver >= 2) { int numAlign = ver / 7 + 2; result -= (25 * numAlign - 10) * numAlign - 55; if (ver >= 7) result -= 36; }
        return result;
    }

    private static int DataCodewords(int ver) => RawModules(ver) / 8 - EccPerBlock[ver] * NumBlocks[ver];

    // ---- Reed–Solomon ----------------------------------------------------------------------------------------------------

    private static byte[] Generator(int degree)
    {
        var result = new byte[degree]; result[degree - 1] = 1; int root = 1;
        for (int i = 0; i < degree; i++)
        {
            for (int j = 0; j < degree; j++) { result[j] = Multiply(result[j], root); if (j + 1 < degree) result[j] ^= result[j + 1]; }
            root = Multiply(root, 0x02);
        }
        return result;
    }

    private static byte[] Remainder(byte[] data, byte[] divisor)
    {
        var result = new byte[divisor.Length];
        foreach (var b in data)
        {
            int factor = b ^ result[0];
            Array.Copy(result, 1, result, 0, result.Length - 1); result[^1] = 0;
            for (int i = 0; i < result.Length; i++) result[i] ^= Multiply(divisor[i], factor);
        }
        return result;
    }

    private static byte Multiply(int x, int y)
    {
        int z = 0;
        for (int i = 7; i >= 0; i--) { z = (z << 1) ^ ((z >> 7) * 0x11D); z ^= ((y >> i) & 1) * x; }
        return (byte)z;
    }

    private static byte[] AddEccAndInterleave(byte[] data, int ver)
    {
        int numBlocks = NumBlocks[ver], blockEcc = EccPerBlock[ver], raw = RawModules(ver) / 8;
        int numShort = numBlocks - raw % numBlocks, shortLen = raw / numBlocks;
        var blocks = new List<byte[]>(); var rs = Generator(blockEcc);
        for (int i = 0, k = 0; i < numBlocks; i++)
        {
            int len = shortLen - blockEcc + (i < numShort ? 0 : 1);
            var dat = data.AsSpan(k, len).ToArray(); k += len;
            var ecc = Remainder(dat, rs);
            if (i < numShort) Array.Resize(ref dat, dat.Length + 1);
            blocks.Add(dat.Concat(ecc).ToArray());
        }
        var result = new byte[raw]; int pos = 0;
        for (int i = 0; i < blocks[0].Length; i++)
            for (int j = 0; j < blocks.Count; j++)
                if (i != shortLen - blockEcc || j >= numShort) result[pos++] = blocks[j][i];
        return result;
    }

    // ---- Drawing -----------------------------------------------------------------------------------------------------------

    private static void Set(bool[,] m, bool[,] fn, int x, int y, bool dark) { m[y, x] = dark; fn[y, x] = true; }

    private static int[] AlignmentPositions(int ver)
    {
        if (ver == 1) return Array.Empty<int>();
        int numAlign = ver / 7 + 2, size = ver * 4 + 17;
        int step = ver == 32 ? 26 : (ver * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2) * 2;
        var result = new int[numAlign]; result[0] = 6;
        for (int i = numAlign - 1, pos = size - 7; i >= 1; i--, pos -= step) result[i] = pos;
        return result;
    }

    private static void DrawFunctionPatterns(bool[,] m, bool[,] fn, int ver)
    {
        int size = ver * 4 + 17;
        for (int i = 0; i < size; i++) { Set(m, fn, 6, i, i % 2 == 0); Set(m, fn, i, 6, i % 2 == 0); }
        void Finder(int cx, int cy)
        {
            for (int dy = -4; dy <= 4; dy++)
                for (int dx = -4; dx <= 4; dx++)
                {
                    int dist = Math.Max(Math.Abs(dx), Math.Abs(dy)), x = cx + dx, y = cy + dy;
                    if (x >= 0 && x < size && y >= 0 && y < size) Set(m, fn, x, y, dist != 2 && dist != 4);
                }
        }
        Finder(3, 3); Finder(size - 4, 3); Finder(3, size - 4);
        var pos = AlignmentPositions(ver); int n = pos.Length;
        for (int i = 0; i < n; i++)
            for (int j = 0; j < n; j++)
            {
                if ((i == 0 && j == 0) || (i == 0 && j == n - 1) || (i == n - 1 && j == 0)) continue;
                for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) Set(m, fn, pos[i] + dx, pos[j] + dy, Math.Max(Math.Abs(dx), Math.Abs(dy)) != 1);
            }
        DrawFormatBits(m, fn, 0);                                                   // reserves the area
        if (ver >= 7)
        {
            int rem = ver;
            for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >> 11) * 0x1F25);
            int bits = ver << 12 | rem;
            for (int i = 0; i < 18; i++)
            {
                bool bit = ((bits >> i) & 1) != 0; int a = size - 11 + i % 3, b = i / 3;
                Set(m, fn, a, b, bit); Set(m, fn, b, a, bit);
            }
        }
    }

    private static void DrawFormatBits(bool[,] m, bool[,] fn, int mask)
    {
        int size = m.GetLength(0), data = 0 << 3 | mask, rem = data;                  // level M = 0
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >> 9) * 0x537);
        int bits = (data << 10 | rem) ^ 0x5412;
        bool Bit(int i) => ((bits >> i) & 1) != 0;
        for (int i = 0; i <= 5; i++) Set(m, fn, 8, i, Bit(i));
        Set(m, fn, 8, 7, Bit(6)); Set(m, fn, 8, 8, Bit(7)); Set(m, fn, 7, 8, Bit(8));
        for (int i = 9; i < 15; i++) Set(m, fn, 14 - i, 8, Bit(i));
        for (int i = 0; i < 8; i++) Set(m, fn, size - 1 - i, 8, Bit(i));
        for (int i = 8; i < 15; i++) Set(m, fn, 8, size - 15 + i, Bit(i));
        Set(m, fn, 8, size - 8, true);
    }

    private static void DrawCodewords(bool[,] m, bool[,] fn, byte[] data, int size)
    {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2)
        {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++)
                for (int j = 0; j < 2; j++)
                {
                    int x = right - j; bool upward = ((right + 1) & 2) == 0; int y = upward ? size - 1 - vert : vert;
                    if (!fn[y, x] && i < data.Length * 8) { m[y, x] = ((data[i >> 3] >> (7 - (i & 7))) & 1) != 0; i++; }
                }
        }
    }

    private static void ApplyMask(bool[,] m, bool[,] fn, int mask)
    {
        int size = m.GetLength(0);
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
            {
                bool invert = mask switch
                {
                    0 => (x + y) % 2 == 0, 1 => y % 2 == 0, 2 => x % 3 == 0, 3 => (x + y) % 3 == 0, 4 => (x / 3 + y / 2) % 2 == 0,
                    5 => x * y % 2 + x * y % 3 == 0, 6 => (x * y % 2 + x * y % 3) % 2 == 0, _ => ((x + y) % 2 + x * y % 3) % 2 == 0,
                };
                if (!fn[y, x] && invert) m[y, x] = !m[y, x];
            }
    }

    // ---- Penalty (the standard's four rules) ---------------------------------------------------------------------------------

    private static long Penalty(bool[,] m)
    {
        int size = m.GetLength(0); long result = 0;
        for (int pass = 0; pass < 2; pass++)
        {
            bool Get(int a, int b) => pass == 0 ? m[a, b] : m[b, a];
            for (int a = 0; a < size; a++)
            {
                bool color = false; int run = 0; var history = new int[7]; 
                for (int b = 0; b < size; b++)
                {
                    if (Get(a, b) == color) { run++; if (run == 5) result += 3; else if (run > 5) result++; }
                    else
                    {
                        FinderAdd(history, run, size); if (!color) result += FinderCount(history, size) * 40L;
                        color = Get(a, b); run = 1;
                    }
                }
                result += TerminateAndCount(color, run, history, size) * 40L;
            }
        }
        for (int y = 0; y < size - 1; y++)
            for (int x = 0; x < size - 1; x++)
            { bool c = m[y, x]; if (c == m[y, x + 1] && c == m[y + 1, x] && c == m[y + 1, x + 1]) result += 3; }
        int dark = 0; foreach (var c in m) if (c) dark++;
        int total = size * size; int k = (int)((Math.Abs(dark * 20L - total * 10L) + total - 1) / total) - 1;
        result += k * 10L;
        return result;
    }

    private static void FinderAdd(int[] history, int run, int size)
    {
        if (history[0] == 0) run += size;
        Array.Copy(history, 0, history, 1, history.Length - 1); history[0] = run;
    }

    private static int FinderCount(int[] h, int size)
    {
        int n = h[1];
        bool core = n > 0 && h[2] == n && h[3] == n * 3 && h[4] == n && h[5] == n;
        return (core && h[0] >= n * 4 && h[6] >= n ? 1 : 0) + (core && h[6] >= n * 4 && h[0] >= n ? 1 : 0);
    }

    private static int TerminateAndCount(bool color, int run, int[] history, int size)
    {
        if (color) { FinderAdd(history, run, size); run = 0; }
        run += size; FinderAdd(history, run, size);
        return FinderCount(history, size);
    }
}
