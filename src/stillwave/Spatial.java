package stillwave;

final class Spatial {
    record Stereo(float left, float right) {
        Stereo plus(Stereo other) {
            return new Stereo(Math.min(1, left + other.left), Math.min(1, right + other.right));
        }
        float peak() { return Math.max(left, right); }
    }

    record Mix(float left, float right, float fromRight, float fromLeft) {
        static final Mix QUIET = new Mix(0, 0, 0, 0);

        static Mix speaker(Stereo pan, int channel) {
            float l = channel == 0 ? 1 : channel == 1 ? .5f : 0;
            float r = 1 - l;
            return new Mix(l * pan.left, r * pan.right, r * pan.left, l * pan.right);
        }

        Mix plus(Mix other) {
            return new Mix(left + other.left, right + other.right, fromRight + other.fromRight, fromLeft + other.fromLeft);
        }

        float peak() { return Math.max(left + fromRight, right + fromLeft); }

        void apply(Audio audio, float volume) {
            float scale = volume / Math.max(1, peak());
            audio.matrix(left * scale, right * scale, fromRight * scale, fromLeft * scale);
        }
    }

    /** A cabinet entering the pocket field should not turn down its neighbours in a single step. */
    static double weight(double distance, int range) {
        double t = Math.clamp((range - distance) / 12, 0, 1);
        return t * t * (3 - 2 * t);
    }

    /** Smooth distance envelope and equal-power pan, relative to the listener's right ear. */
    static Stereo gain(double dx, double dy, double dz, double yaw, int range, float volume) {
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double radius = Math.clamp((distance - 1.5) / (range - 1.5), 0, 1);
        double level = volume * (1 - radius * radius * (3 - 2 * radius));
        double angle = Math.toRadians(yaw);
        double pan = -.94 * (dx * Math.cos(angle) + dz * Math.sin(angle)) / Math.max(1, distance);
        return new Stereo((float)(level * Math.sqrt(.5 - .5 * pan)), (float)(level * Math.sqrt(.5 + .5 * pan)));
    }
}
