package com.example.ar_campus_nav;

import java.util.ArrayList;
import java.util.List;

/** Measured route in metres, with Y up. Only the ordered cursor moves.
 * Neither the AR camera transform nor the saved vertices are corrected here. */
public final class RouteWindow {
    private static final float NEAR = .85f;
    private static final float RADIUS = 7.5f;
    private final List<float[]> path;
    private final float[] at;
    private int pending = -1;
    private float pendingAt;
    private long pendingTime;
    private int nearCorner = -1;
    private long nearTime;

    public RouteWindow(List<float[]> points) {
        if (points.size() < 2) throw new IllegalArgumentException("Route too short");
        path = points;
        at = new float[points.size()];
        for (int i = 1; i < at.length; i++) {
            at[i] = at[i-1] + distance(points.get(i-1), points.get(i));
        }
    }

    public static final class Match {
        public final int index;
        public final float fraction, error, remaining, rise;
        private final int aim;
        private final float aimFraction;
        private Match(int index, float fraction, float error, float remaining, float rise,
                      int aim, float aimFraction) {
            this.index = index;
            this.fraction = fraction;
            this.error = error;
            this.remaining = remaining;
            this.rise = rise;
            this.aim = aim;
            this.aimFraction = aimFraction;
        }
        public float[] directionTarget(List<float[]> world) {
            return mix(world.get(aim-1), world.get(aim), aimFraction);
        }
    }

    public static final class Ribbon {
        public final List<float[]> points;
        public final boolean reachesDestination;
        Ribbon(List<float[]> points, boolean end) {
            this.points = points;
            reachesDestination = end;
        }
    }

    private static float sq(float a) { return a*a; }
    private static float distance(float[] a, float[] b) {
        return (float)Math.sqrt(sq(a[0]-b[0]) + sq(a[1]-b[1]) + sq(a[2]-b[2]));
    }
    private static float[] mix(float[] a, float[] b, float f) {
        return new float[]{a[0]+(b[0]-a[0])*f, a[1]+(b[1]-a[1])*f, a[2]+(b[2]-a[2])*f};
    }
    private static float clamp(float t) { return Math.max(0, Math.min(1, t)); }
    private float projection(int i, float[] p) {
        float[] a = path.get(i-1), b = path.get(i);
        float x = b[0]-a[0], y = b[1]-a[1], z = b[2]-a[2];
        float d = x*x + y*y + z*z;
        return d < .000001f ? 1 : clamp(((p[0]-a[0])*x+(p[1]-a[1])*y+(p[2]-a[2])*z)/d);
    }
    private float offset(int i, float t) { return at[i-1] + t*(at[i]-at[i-1]); }
    private int segment(int i, float s) {
        while (i < at.length-1 && s > at[i]) i++;
        return i;
    }
    private float fraction(int i, float s) {
        float len = at[i]-at[i-1];
        return len < .001f ? 1 : clamp((s-at[i-1])/len);
    }

    public void reset() {
        pending = nearCorner = -1;
    }

    /**
     * A mapped phone can swing a little wider at a turn than the visitor.
     * A missed corner needs a recent close approach AND forward movement
     * on a better-fitting adjacent part of this very same 3D walk.
     */
    public Match locate(int index, float[] p, long now) {
        int last = at.length-1;
        int i = index;
        float t = projection(i,p);
        float err = distance(p, mix(path.get(i-1),path.get(i),t));
        while (i < last && i-index < 6) {
            float corner = distance(p,path.get(i));
            float s = offset(i,t);
            if (corner <= NEAR) {
                nearCorner = i;
                nearTime = now;
            }
            // A percentage alone can abandon metres of a long corridor.
            if (corner <= NEAR && at[i]-s <= .10f && t >= .85f) {
                i++;
                reset();
            } else {
                if (nearCorner != i || now-nearTime > 2_000_000_000L || err > 1.8f) {
                    pending = -1;
                    break;
                }
                int best = -1;
                // Start collecting motion as soon as the next edge fits
                // slightly better. At a narrow landing the visitor may
                // finish turning just as the evidence becomes decisive.
                float bestError = err-.025f;
                float bestAt = 0;
                // This small recovery window is independent of drawing range.
                // Do not skip a long edge, a landing or a distant return flight.
                for (int j=i+1; j<=Math.min(last,i+3) && at[j-1]-s <= 2.25f; j++) {
                    if (at[j-1]-at[i] > .75f) break;
                    float u = projection(j,p);
                    float pos = offset(j,u);
                    if (pos-s > 2.25f || pos-at[i] < .12f) continue;
                    float e = distance(p,mix(path.get(j-1),path.get(j),u));
                    if (e <= NEAR && e < bestError) {
                        best = j;
                        bestAt = pos;
                        bestError = e;
                    }
                }
                if (best < 0) {
                    pending = -1;
                    break;
                }
                if (pending != i || now-pendingTime > 1_000_000_000L || bestAt < pendingAt-.05f) {
                    pending = i;
                    pendingAt = bestAt;
                    pendingTime = now;
                    break;
                }
                if (bestError > err-.10f || now-pendingTime < 80_000_000L ||
                        bestAt-pendingAt < .10f) break;
                i = best;
                reset();
            }
            t = projection(i,p);
            err = distance(p,mix(path.get(i-1),path.get(i),t));
            if (i-index >= 3) break;
        }
        float s = offset(i,t);
        // Aim along the line instead of turning back toward a tiny intermediate point.
        float ahead = s + 1.15f;
        int aim = segment(i, ahead);
        float look = s + 3.5f;
        int j = segment(i, look);
        float rise = mix(path.get(j-1),path.get(j),fraction(j,look))[1]
                - mix(path.get(i-1),path.get(i),t)[1];
        return new Match(i,t,err,at[last]-s,rise,aim,fraction(aim,ahead));
    }

    // Positive exit root for a segment that starts inside the anchor sphere.
    private static float exitFraction(float[] a, float[] b, float[] center, float length) {
        float dot = 0, d2 = 0;
        for (int k=0; k<3; k++) {
            float v = a[k]-center[k];
            dot += v*(b[k]-a[k]);
            d2 += v*v;
        }
        float q = length*length;
        return clamp(((float)Math.sqrt(Math.max(0,dot*dot+q*(RADIUS*RADIUS-d2)))-dot)/q);
    }

    /** Clip actual segments to the sphere. A turn can stay near the anchor
     * for much longer than radius minus current distance would suggest. */
    public static Ribbon ribbon(List<float[]> world, float[] anchor, Match match) {
        int i = match.index;
        float[] start = mix(world.get(i-1),world.get(i),match.fraction);
        if (distance(anchor,start) >= RADIUS) return null;
        List<float[]> points = new ArrayList<>();
        points.add(start);
        float budget = Math.abs(match.rise) >= .45f ? 8f : 6f;
        float[] prev = start;
        float walked = 0;
        for (; i < world.size(); i++) {
            float[] target = world.get(i);
            float len = distance(prev,target);
            if (len < .0001f) continue;
            // Avoid drawing a second, overlapping flight through the ceiling.
            if (walked > 1.5f && Math.abs(prev[1]-start[1]) > .45f) {
                float dx = prev[0]-start[0], dz = prev[2]-start[2];
                float tx = target[0]-prev[0], tz = target[2]-prev[2];
                if (tx*dx+tz*dz < -.55f*Math.sqrt((tx*tx+tz*tz)*(dx*dx+dz*dz))) {
                    return new Ribbon(points,false);
                }
            }
            float t = Math.min(1f,(budget-walked)/len);
            if (distance(anchor,target) > RADIUS) {
                t = Math.min(t,exitFraction(prev,target,anchor,len));
            }
            if (t < 1f) {
                if (t*len > .0001f) points.add(mix(prev,target,t));
                return points.size() > 1 ? new Ribbon(points,false) : null;
            }
            points.add(target);
            walked += len;
            prev = target;
        }
        if (points.size() == 1) points.add(world.get(world.size()-1));
        return new Ribbon(points,true);
    }
}
