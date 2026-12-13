package com.example.ar_campus_nav;

import java.util.Collections;
import java.util.List;
import java.util.Arrays;
import java.util.Random;
import static com.example.ar_campus_nav.RouteWindow.*;

/** Runs the actual Android progress and clipping code without camera hardware. */
public final class RouteWindowTest {
    private static float[] p(double x, double up, double z) {
        return new float[]{(float)x,(float)up,(float)z};
    }
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
    private static void close(float a, double b) {
        check(Math.abs(a-b)<.001, a+" != "+b);
    }
    private static double distance(float[] a,float[] b) {
        double d=0;
        for (int i=0;i<3;i++) d+=Math.pow(a[i]-b[i],2);
        return Math.sqrt(d);
    }
    private static void staircase(double sign, double miss, double heightError, boolean tiny) {
        List<float[]> points=Arrays.asList(p(-2,0,0), p(0,0,0),
            p(0,0,tiny?.12:0), p(0,1.8*sign,3), p(0,1.8*sign,5));
        RouteWindow w=new RouteWindow(points);
        int index=1;
        float remaining=Float.MAX_VALUE;
        for(int step=-10;step<=30;step++){
            double z=Math.max(0,.1*step);
            float[] phone=p(Math.min(0,step*.1)-miss, sign*.60*z+heightError, z);
            Match m=w.locate(index,phone,(step+10)*100_000_000L);
            check(m.index>=index && m.remaining<=remaining+.001,"reversed at corner");
            if (step>=10) {
                check(m.index>=3 && m.error<=.85,"stuck on approach "+miss+" "+heightError+" "+sign+" "+tiny+" at "+step+" index "+m.index+" error "+m.error);
                check(m.directionTarget(points)[2]>phone[2],"arrow pointing back downstairs");
            }
            if(step==10) check(m.rise*sign>.8,"wrong stair cue");
            index=m.index;
            remaining=m.remaining;
        }
        check(remaining<2.4,"did not reach landing");
    }

    // A 1 m landing between two flights. A visitor with a phone to one
    // side may have only a short stretch in which to confirm the turn.
    private static void landing(List<float[]> path, double side, double lift, double speed, int seed) {
        Random random = new Random(seed);
        RouteWindow w = new RouteWindow(path);
        long time = 0;
        int index = 1;
        for (int j=1; j<path.size(); j++) {
            float[] a = path.get(j-1), b = path.get(j);
            int frames = (int)Math.ceil(distance(a,b)/speed*15);
            for (int f=0; f<=frames; f++) {
                time += 66_666_667L;
                double fraction = (double)f/frames;
                float[] phone = new float[3];
                for (int k=0; k<3; k++) {
                    phone[k] = (float)(a[k]+(b[k]-a[k])*fraction+.015*random.nextGaussian());
                }
                phone[0] += side;
                phone[1] += lift+.04*Math.sin(time/1.6e8);
                phone[2] += side*.5;
                Match sample = w.locate(index,phone,time);
                check(sample.index>=index && sample.index<=j+2,"moved to another flight");
                check(sample.error<=1.8f,"turn would trigger a position check");
                index = sample.index;
            }
        }
        check(index==path.size()-1,"missed landing");
    }

    private static void landingSweep() {
        List<float[]> path = Arrays.asList(p(-4,0,0),p(0,0,0),p(0,0,.3),p(0,.85,1.5),
            p(0,1.7,2.9),p(0,1.7,3.55),p(1,1.7,3.55),p(1,1.7,2.9),p(1,2.5,1.5),
            p(1,3.4,0),p(1,3.4,-.4),p(4,3.4,-.4));
        int count = 0;
        for (int direction=0; direction<2; direction++) {
            for (int x=-5; x<=5; x++) for (int y=-3; y<=3; y++) {
                for (double speed : new double[]{.35,.75,1.10,1.5}) for (int seed=1; seed<=5; seed++) {
                    landing(path,x*.1,y*.1,speed,seed);
                    count++;
                }
            }
            Collections.reverse(path);
        }
        System.out.println(count+" noisy two-flight walks with a narrow landing passed.");
    }

    public static void main(String[] args) {
        landingSweep();
        for(int i=0;i<=7;i++) for(int j=-2;j<=2;j++)
            for(double sign:new double[]{-1,1}) for(boolean tiny:new boolean[]{false,true})
                staircase(sign,i*.1,j*.1,tiny);
        System.out.println("160 climbs and descents with rounded corners, phone-height offsets and short edges passed.");
        List<float[]> stairs=Arrays.asList(p(-2,0,0),p(0,0,0),p(0,1.8,3),p(0,3.6,0));
        RouteWindow w=new RouteWindow(stairs);
        Match m=w.locate(1,p(-.4,0,0),0);
        for(int i=1;i<20;i++){
            m=w.locate(m.index,p(-.4,.28,.45),i*100_000_000L);
            check(m.index==1,"a motionless phone crossed the corner");
        }
        w.reset();
        for(int i=0;i<8;i++){
            m=w.locate(1,p(0,3.6-i*.1,i*.1),i*100_000_000L);
            check(m.index==1 && m.error>1.8,"snapped to an overlapping flight");
        }
        m=w.locate(1,p(-.4,0,0),1_000_000_000L);
        w.reset();
        for(int i=0;i<5;i++){
            m=w.locate(1,p(0,.7+i*.1,1.2+i*.1),1_100_000_000L+i*100_000_000L);
            check(m.index==1,"lost tracking reused an earlier turn");
        }
        List<float[]> straight=Arrays.asList(p(0,0,0),p(0,0,20),p(0,0,21));
        RouteWindow flat=new RouteWindow(straight);
        m=flat.locate(1,p(0,0,18),0);
        check(m.index==1,"advanced two metres early on a long edge");
        close(m.remaining,3);
        Ribbon end=ribbon(straight,p(0,1,18),m);
        check(end.reachesDestination && end.points.size()==3,"lost real destination");
        m=flat.locate(1,p(0,0,0),0);
        Ribbon clip=ribbon(straight,p(0,1,0),m);
        check(!clip.reachesDestination,"artificial arrival");
        close(clip.points.get(1)[2],6);
        check(ribbon(straight,p(8,0,0),m)==null,"anchor too far");
        List<float[]> climb=Arrays.asList(p(0,0,0),p(0,2,4),p(5,4,4));
        m=new RouteWindow(climb).locate(1,p(0,0,0),0);
        Ribbon longView=ribbon(climb,p(0,1,0),m);
        check(!longView.reachesDestination && longView.points.size()==3,"missing stair turn");
        close((float)(distance(climb.get(0),climb.get(1))+
            distance(climb.get(1),longView.points.get(2))),8);
        Ribbon turn=ribbon(stairs,p(0,1,0),w.locate(2,p(0,0,0),0));
        check(!turn.reachesDestination && turn.points.size()==2,"stacked return flight visible");
        Random rng=new Random(26);
        for(int k=0;k<1000;k++){
            double angle=rng.nextDouble()*2*Math.PI;
            float[] anchor=p(Math.sin(angle)*5,1.3,Math.cos(angle)*5);
            Ribbon view=ribbon(climb,anchor,m);
            for(float[] vertex:view.points)
                check(distance(vertex,anchor)<=7.5001,"escaped local anchor");
            check(!view.reachesDestination,"false arrival after clipping");
        }
        System.out.println("Wrong floors, tracking reset, stationary turns, real endpoint and 1,000 anchor clips passed.");
    }
}
