package dev.utkats;

/** Recover the drawing inside a ColorOS notification tile, before tinting it. */
final class ColorOsGlyph {
    private ColorOsGlyph() {}

    static int[] extract(int[] src, int size, int l, int t, int r, int b) {
        int w = r - l, h = b - t;
        if (Math.min(w,h) < 12) return null;
        int[] out = new int[src.length];
        int mx = Math.max(2, w / 12), my = Math.max(2, h / 12);
        int solid = 0, edge = 0, area = 0;
        // Estimate the background from the four sides at each point. Interpolation
        // follows gradients and works with light-on-dark and dark-on-light tiles.
        for (int y = t + my; y < b - my; y++) {
            for (int x = l + mx; x < r - mx; x++) {
                int i = y * size + x, c = src[i];
                if ((c >>> 24) < 64) continue;
                int left = src[y * size + l + mx], right = src[y * size + r - mx - 1];
                int top = src[(t + my) * size + x], bottom = src[(b - my - 1) * size + x];
                if (((left & right & top & bottom) >>> 24) < 128) continue;
                int dx = x - l - mx, dy = y - t - my;
                int sx = w - 2*mx - 1, sy = h - 2*my - 1;
                int diff = 0;
                for (int shift = 0; shift <= 16; shift += 8) {
                    int u = (((left >> shift) & 255)*(sx-dx) + ((right >> shift) & 255)*dx) / sx;
                    int v = (((top >> shift) & 255)*(sy-dy) + ((bottom >> shift) & 255)*dy) / sy;
                    diff = Math.max(diff, Math.abs(((c >> shift) & 255) - (u+v)/2));
                }
                int a = Math.min(255, Math.max(0, (diff - 29)*6)) * (c >>> 24) / 255;
                out[i] = (a << 24) | 0xffffff;
                area++;
                if (a >= 128) {
                    solid++;
                    if (dx < 2 || dy < 2 || dx > sx-2 || dy > sy-2) edge++;
                }
            }
        }
        // Avoid turning an already monochrome shape or an ambiguous tile into noise.
        return solid > area/30 && solid < area*4/5 && edge < solid/6 ? out : null;
    }
}
