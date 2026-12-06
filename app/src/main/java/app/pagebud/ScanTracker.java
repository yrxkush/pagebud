package app.pagebud;

/** Analyze only continuous runs of confident, sharp, well-framed observations. */
final class ScanTracker {
    float[] shown;
    private float[] anchor;
    private long since, last;
    private int samples;

    boolean update(float[] points, double score, double sharp, long now) {
        if (points == null) {
            shown = null;
            anchor = null;
            samples = 0;
            return false;
        }
        boolean moved = shown == null || now - last > 450 || gap(shown, points) > .065;
        if (moved) shown = points.clone();
        else for (int i = 0; i < 8; i++) shown[i] += .38f * (points[i] - shown[i]);
        last = now;
        boolean eligible = score >= .70 && sharp >= .55;
        for (float coordinate : points) eligible &= coordinate > .025 && coordinate < .975;
        if (!eligible) {
            anchor = null;
            samples = 0;
            return false;
        }
        if (moved || anchor == null || gap(anchor, points) > .018) {
            anchor = points.clone();
            since = now;
            samples = 0;
        }
        return ++samples >= 5 && now - since >= 850;
    }

    static double gap(float[] a, float[] b) {
        double maximum = 0;
        for (int i = 0; i < 8; i += 2)
            maximum = Math.max(maximum, Math.hypot(a[i] - b[i], a[i + 1] - b[i + 1]));
        return maximum;
    }
}
