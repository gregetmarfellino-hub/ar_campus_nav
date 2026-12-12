package com.example.ar_campus_nav;

import com.google.ar.core.Pose;

/** Use the ARCore Pose implementation with no Android camera or session. */
public final class RoutePoseTest {
    private static void assertNear(Pose a, Pose b) {
        float[][] points = {{0,0,0}, {1,0,0}, {0,1,0}, {0,0,-10}};
        for (float[] p : points) {
            float[] ap = a.transformPoint(p), bp = b.transformPoint(p);
            for (int i=0; i<3; i++) {
                if (!(Math.abs(ap[i]-bp[i]) < .001)) throw new AssertionError("Wrong route transform");
            }
        }
    }

    public static void main(String[] args) {
        int total = 0;
        for (float a : new float[]{-90,0,32,75,179})
        for (float b : new float[]{-175,-38,12,90,175})
        for (float h : new float[]{-4,0,4}) {
            Pose start = SceneTransforms.fromRoute(1,.3f,0,a);
            Pose checkpoint = SceneTransforms.fromRoute(2,.3f+h,53,b);
            double c = Math.cos(Math.toRadians(a)), s = Math.sin(Math.toRadians(a));
            // Same offsets as RouteScenes.build, measured in the start frame.
            Pose rel = SceneTransforms.fromRoute((float)(c-53*s),h,(float)(s+53*c),b-a);
            Pose actual = SceneTransforms.recoverStart(checkpoint,rel);
            assertNear(start,actual);
            float[] d = rel.getTranslation();
            Pose local = SceneTransforms.localAnchor(actual,d);
            assertNear(actual,local.compose(Pose.makeTranslation(-d[0],-d[1],-d[2])));
            double[] cv = SceneTransforms.worldFromCamera(start);
            double[] marker = EntranceScene.upright(EntranceScene.pos(cv),
                    EntranceScene.scale(EntranceScene.axis(cv,2),-1));
            assertNear(start,SceneTransforms.marker(marker));
            total++;
        }
        System.out.println(total+" rotated and elevated ARCore checkpoint and streaming round trips passed.");
    }
}
