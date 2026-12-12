package com.example.ar_campus_nav;

import com.google.ar.core.Pose;

/** Coordinate conversions shared by entrance and internal checkpoint scans. */
public final class SceneTransforms {
    private SceneTransforms() {}

    public static double[] worldFromCamera(Pose pose) {
        // Image axes are right, down, forward. The ARCore physical camera
        // points down -Z with +Y up. Never use the display-oriented pose here.
        float[][] columns = {pose.getTransformedAxis(0, 1), pose.getTransformedAxis(1, -1),
                pose.getTransformedAxis(2, -1), pose.getTranslation()};
        double[] world = new double[12];
        for (int i = 0; i < world.length; i++) world[i] = columns[i % 4][i / 4];
        return world;
    }

    private static Pose upright(float x, float y, float z, double yaw) {
        return new Pose(new float[]{x, y, z},
                new float[]{0, (float)Math.sin(yaw / 2), 0, (float)Math.cos(yaw / 2)});
    }

    public static Pose marker(double[] m) {
        return upright((float)m[3], (float)m[7], (float)m[11], Math.atan2(m[2], m[10]));
    }

    public static Pose fromRoute(float right, float up, float forward, float facingDegrees) {
        return upright(right, up, -forward, -Math.toRadians(facingDegrees));
    }

    public static Pose recoverStart(Pose worldFromMarker, Pose startFromMarker) {
        return worldFromMarker.compose(startFromMarker.inverse());
    }

    public static Pose localAnchor(Pose start, float[] offset) {
        return start.compose(Pose.makeTranslation(offset[0], offset[1], offset[2]));
    }
}
