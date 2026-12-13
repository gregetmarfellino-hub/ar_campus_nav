package com.example.ar_campus_nav;

import java.nio.ByteBuffer;
import java.util.*;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.*;
import org.opencv.features2d.ORB;
import org.opencv.imgproc.Imgproc;

/**
 * A small offline map of an entrance. World poses are 3x4 row-major rigid
 * transforms. The camera convention is right, down, forward. Only marker-local
 * points and their descriptors are persisted, never an AR session's origin.
 * All native objects are confined to a single worker.
 */
public final class EntranceScene {
    private static final int MIN = 40, MAX = 384, MAGIC = 0x41525331; // ARS1
    private final ORB orb = ORB.create(1600, 1.2f, 8, 19, 0, 2, ORB.HARRIS_SCORE, 31, 10);

    static double[] add(double[] a, double[] b) {
        return new double[]{a[0]+b[0], a[1]+b[1], a[2]+b[2]};
    }
    static double[] sub(double[] a, double[] b) {
        return new double[]{a[0]-b[0], a[1]-b[1], a[2]-b[2]};
    }
    static double[] scale(double[] a, double k) {
        return new double[]{a[0]*k, a[1]*k, a[2]*k};
    }
    static double dot(double[] a, double[] b) { return a[0]*b[0]+a[1]*b[1]+a[2]*b[2]; }
    static double norm(double[] a) { return Math.sqrt(dot(a,a)); }
    static double[] unit(double[] a) { return scale(a, 1/Math.max(1e-12,norm(a))); }
    static double[] pos(double[] t) { return new double[]{t[3],t[7],t[11]}; }
    static double[] axis(double[] t, int j) { return new double[]{t[j],t[j+4],t[j+8]}; }
    static double[] rotate(double[] t, double[] p) {
        return new double[]{t[0]*p[0]+t[1]*p[1]+t[2]*p[2],
            t[4]*p[0]+t[5]*p[1]+t[6]*p[2], t[8]*p[0]+t[9]*p[1]+t[10]*p[2]};
    }
    static double[] point(double[] t, double[] p) { return add(rotate(t,p),pos(t)); }
    static double[] inverse(double[] t) {
        double[] r = {t[0],t[4],t[8],0,t[1],t[5],t[9],0,t[2],t[6],t[10],0};
        double[] v = rotate(r,pos(t));
        for (int i=0;i<3;i++) r[4*i+3] = -v[i];
        return r;
    }
    static double[] compose(double[] a, double[] b) {
        double[] t = new double[12];
        for (int j=0;j<4;j++) {
            double[] v = j==3 ? point(a,pos(b)) : rotate(a,axis(b,j));
            for (int i=0;i<3;i++) t[4*i+j] = v[i];
        }
        return t;
    }
    static double[] upright(double[] p, double[] z) {
        double[] back = unit(new double[]{z[0],0,z[2]});
        return new double[]{back[2],0,back[0],p[0],0,1,0,p[1],-back[0],0,back[2],p[2]};
    }
    static boolean agrees(double[] a, double[] b, double distance, double degrees) {
        return norm(sub(pos(a),pos(b))) <= distance &&
            dot(axis(a,2),axis(b,2)) >= Math.cos(Math.toRadians(degrees));
    }

    public static final class View {
        final int w,h;
        final double fx,fy,cx,cy;
        final double[] world,camera;
        final Point[] pixels;
        final byte[] desc;
        final long time;
        View(int w, int h, double fx, double fy, double cx, double cy, double[] world,
             Point[] pixels, byte[] desc, long time) {
            this.w=w; this.h=h; this.fx=fx; this.fy=fy; this.cx=cx; this.cy=cy;
            this.world=world; camera=inverse(world); this.pixels=pixels; this.desc=desc; this.time=time;
        }
        double[] ray(Point p) {
            return unit(rotate(world,new double[]{(p.x-cx)/fx,(p.y-cy)/fy,1}));
        }
        double error(double[] xyz, Point p) {
            if (!(xyz[2]>.25)) return Double.POSITIVE_INFINITY;
            return Math.hypot(fx*xyz[0]/xyz[2]+cx-p.x, fy*xyz[1]/xyz[2]+cy-p.y);
        }
    }

    public View extract(byte[] gray, int w, int h, double fx, double fy, double cx, double cy,
                        double[] world, long nanos) {
        if (w<=0 || h<=0 || gray.length!=w*h || !(fx>0 && fy>0)) throw new IllegalArgumentException();
        for (double x:world) if (!Double.isFinite(x)) throw new IllegalArgumentException();
        Mat raw=new Mat(h,w,CvType.CV_8U), small=new Mat(), mask=new Mat(), desc=new Mat();
        MatOfKeyPoint keys=new MatOfKeyPoint();
        try {
            raw.put(0,0,gray);
            double s=Math.min(1,800.0/Math.max(w,h));
            int sw=(int)Math.round(w*s), sh=(int)Math.round(h*s);
            if (s<1) Imgproc.resize(raw,small,new Size(sw,sh),0,0,Imgproc.INTER_AREA);
            orb.detectAndCompute(s<1 ? small : raw,mask,keys,desc);
            KeyPoint[] kp=keys.toArray();
            Point[] pixels=new Point[kp.length];
            for (int i=0;i<kp.length;i++) pixels[i]=kp[i].pt;
            byte[] data=new byte[kp.length*32];
            if (data.length>0) desc.get(0,0,data);
            double sx=(double)sw/w,sy=(double)sh/h;
            return new View(sw,sh,fx*sx,fy*sy,(cx+.5)*sx-.5,(cy+.5)*sy-.5,world,pixels,data,nanos);
        } finally { raw.release(); small.release(); mask.release(); keys.release(); desc.release(); }
    }

    // Reciprocal nearest neighbours and a ratio test reject ambiguous repeats.
    private List<DMatch> pairs(byte[] from, byte[] to) {
        List<DMatch> out=new ArrayList<>();
        if (from.length<64 || to.length<64) return out;
        Mat a=new Mat(from.length/32,32,CvType.CV_8U), b=new Mat(to.length/32,32,CvType.CV_8U);
        // Read two flat result matrices per direction. Creating one native
        // MatOfDMatch per keypoint per direction stalls the camera on larger
        // searches and creates thousands of JNI objects on every attempt.
        Mat distances=new Mat(), indices=new Mat();
        try {
            a.put(0,0,from); b.put(0,0,to);
            int[] ab=new int[2*a.rows()], ba=new int[2*b.rows()];
            int[] da=new int[ab.length], db=new int[ba.length];
            Core.batchDistance(a,b,distances,CvType.CV_32S,indices,Core.NORM_HAMMING,2);
            distances.get(0,0,da); indices.get(0,0,ab);
            Core.batchDistance(b,a,distances,CvType.CV_32S,indices,Core.NORM_HAMMING,2);
            distances.get(0,0,db); indices.get(0,0,ba);
            for (int i=0;i<ab.length;i+=2) {
                int j=ab[i]*2;
                if (j>=0 && ba[j]==i/2 && distinct(da,i) && distinct(db,j))
                    out.add(new DMatch(i/2,ab[i],(float)da[i]));
            }
            return out;
        } finally {
            distances.release(); indices.release();
            a.release(); b.release();
        }
    }
    private static boolean distinct(int[] distances, int i) {
        return distances[i]<=65 && distances[i]<.79*distances[i+1];
    }

    static double[] triangulate(View a, Point p, View b, Point q) {
        double[] u=a.ray(p),v=b.ray(q),delta=sub(pos(b.world),pos(a.world));
        double d=dot(u,v),den=1-d*d;
        if (den<.0012) return null; // about two degrees of parallax
        double du=dot(delta,u),dv=dot(delta,v);
        double s=(du-d*dv)/den,t=(d*du-dv)/den;
        if (s<.35 || t<.35 || s>7 || t>7) return null;
        double[] x=add(pos(a.world),scale(u,s)),y=add(pos(b.world),scale(v,t));
        double[] mid=scale(add(x,y),.5);
        if (norm(sub(x,y))>.035 || a.error(point(a.camera,mid),p)>1.8 ||
            b.error(point(b.camera,mid),q)>1.8) return null;
        return mid;
    }

    private static boolean spread(List<Point> points, View v) {
        double minX=v.w,minY=v.h,maxX=0,maxY=0;
        Set<Integer> cells=new HashSet<>();
        double xx=0,yy=0,xy=0,sx=0,sy=0;
        for (Point p:points) {
            minX=Math.min(minX,p.x); maxX=Math.max(maxX,p.x);
            minY=Math.min(minY,p.y); maxY=Math.max(maxY,p.y);
            double x=p.x/v.w,y=p.y/v.h;
            cells.add((int)(4*x)+4*(int)(4*y));
            sx+=x; sy+=y; xx+=x*x; yy+=y*y; xy+=x*y;
        }
        int n=points.size();
        if (n==0) return false;
        xx=xx/n-sx*sx/n/n; yy=yy/n-sy*sy/n/n; xy=xy/n-sx*sy/n/n;
        return cells.size()>=4 && maxX-minX>.22*v.w && maxY-minY>.22*v.h && xx*yy-xy*xy>.00007;
    }

    public static final class Model {
        final double[][] xyz;
        final byte[] first,second;
        Model(int n) { xyz=new double[n][3]; first=new byte[32*n]; second=new byte[32*n]; }
        public int size() { return xyz.length; }
        public byte[] encode() {
            ByteBuffer out=ByteBuffer.allocate(8+76*size());
            out.putInt(MAGIC).putInt(size());
            for (int i=0;i<size();i++) {
                for (double x:xyz[i]) out.putFloat((float)x);
                out.put(first,32*i,32).put(second,32*i,32);
            }
            return out.array();
        }
        public static Model decode(byte[] bytes) {
            if (bytes==null || bytes.length<8) throw new IllegalArgumentException("Missing scene");
            ByteBuffer in=ByteBuffer.wrap(bytes);
            int magic=in.getInt(),n=in.getInt();
            if (magic!=MAGIC || n<MIN || n>MAX || bytes.length!=8+n*76)
                throw new IllegalArgumentException("Invalid entrance scene");
            Model m=new Model(n);
            for (int i=0;i<n;i++) {
                for (int j=0;j<3;j++) {
                    double x=in.getFloat();
                    if (!Double.isFinite(x) || Math.abs(x)>16) throw new IllegalArgumentException("Invalid point");
                    m.xyz[i][j]=x;
                }
                in.get(m.first,32*i,32).get(m.second,32*i,32);
            }
            return m;
        }
    }

    public static final class Capture {
        public final Model model;
        public final double[] marker;
        Capture(Model model, double[] marker) { this.model=model; this.marker=marker; }
    }

    Capture build(View a, View b) {
        List<DMatch> matches=pairs(a.desc,b.desc);
        matches.sort(Comparator.comparingDouble(m->m.distance));
        List<double[]> world=new ArrayList<>();
        List<Point> pixels=new ArrayList<>();
        List<DMatch> kept=new ArrayList<>();
        int[] bins=new int[36];
        double nearest=Double.POSITIVE_INFINITY;
        double[] center=null;
        for (DMatch match:matches) {
            Point p=a.pixels[match.queryIdx],q=b.pixels[match.trainIdx];
            int cell=Math.min(5,(int)(6*p.x/a.w))+6*Math.min(5,(int)(6*p.y/a.h));
            if (bins[cell]>=24) continue;
            double[] xyz=triangulate(a,p,b,q);
            if (xyz==null) continue;
            bins[cell]++;
            world.add(xyz); pixels.add(p); kept.add(match);
            double r=Math.hypot((p.x-a.cx)/a.w,(p.y-a.cy)/a.h);
            if (r<nearest) { nearest=r; center=xyz; }
            if (kept.size()==MAX) break;
        }
        if (kept.size()<MIN || !spread(pixels,a) || center==null) return null;
        double[] look=axis(a.world,2);
        if (Math.hypot(look[0],look[2])<.35) return null;
        double[] marker=upright(center,look),inv=inverse(marker);
        Model model=new Model(kept.size());
        for (int i=0;i<kept.size();i++) {
            DMatch m=kept.get(i);
            model.xyz[i]=point(inv,world.get(i));
            System.arraycopy(a.desc,m.queryIdx*32,model.first,i*32,32);
            System.arraycopy(b.desc,m.trainIdx*32,model.second,i*32,32);
        }
        return new Capture(model,marker);
    }

    // Solve marker to physical camera and transform into this phone's AR session.
    double[] estimate(Model m, View v) {
        List<DMatch> all=pairs(m.first,v.desc);
        all.addAll(pairs(m.second,v.desc));
        all.sort(Comparator.comparingDouble(x->x.distance));
        Set<Integer> seenPoint=new HashSet<>(),seenPixel=new HashSet<>();
        List<Point3> object=new ArrayList<>();
        List<Point> image=new ArrayList<>();
        for (DMatch match:all) {
            if (seenPoint.contains(match.queryIdx) || seenPixel.contains(match.trainIdx)) continue;
            seenPoint.add(match.queryIdx); seenPixel.add(match.trainIdx);
            double[] x=m.xyz[match.queryIdx];
            object.add(new Point3(x[0],x[1],x[2]));
            image.add(v.pixels[match.trainIdx]);
        }
        if (object.size()<20 || !spread(image,v)) return null;
        MatOfPoint3f obj=new MatOfPoint3f();
        MatOfPoint2f pix=new MatOfPoint2f();
        MatOfDouble dist=new MatOfDouble(0,0,0,0);
        Mat k=new Mat(3,3,CvType.CV_64F),rv=new Mat(),tv=new Mat(),in=new Mat(),rot=new Mat();
        try {
            k.put(0,0,v.fx,0,v.cx,0,v.fy,v.cy,0,0,1);
            obj.fromList(object); pix.fromList(image);
            if (!Calib3d.solvePnPRansac(obj,pix,k,dist,rv,tv,false,150,3.0f,.995,in,Calib3d.SOLVEPNP_EPNP))
                return null;
            int n=(int)in.total();
            if (n<20 || n<.55*object.size()) return null;
            int[] ids=new int[n]; in.get(0,0,ids);
            List<Point3> good=new ArrayList<>(); List<Point> observed=new ArrayList<>();
            for (int id:ids) { good.add(object.get(id)); observed.add(image.get(id)); }
            if (!spread(observed,v)) return null;
            obj.fromList(good); pix.fromList(observed);
            Calib3d.solvePnPRefineLM(obj,pix,k,dist,rv,tv);
            Calib3d.Rodrigues(rv,rot);
            double[] r=new double[9],t=new double[3];
            rot.get(0,0,r); tv.get(0,0,t);
            double[] cameraFromMarker={r[0],r[1],r[2],t[0],r[3],r[4],r[5],t[1],r[6],r[7],r[8],t[2]};
            for (double x:cameraFromMarker) if (!Double.isFinite(x)) return null;
            if (t[2]<.15 || norm(t)>8) return null;
            double sq=0;
            for (int i=0;i<n;i++) {
                // RANSAC indexes the filtered match list, not the serialized model.
                Point3 p=good.get(i);
                double err=v.error(point(cameraFromMarker,new double[]{p.x,p.y,p.z}),observed.get(i));
                sq+=err*err;
            }
            if (!(sq/n<4.0)) return null;
            double[] world=compose(v.world,cameraFromMarker);
            if (world[5]<Math.cos(Math.toRadians(7))) return null;
            return upright(pos(world),axis(world,2));
        } finally {
            obj.release(); pix.release(); dist.release(); k.release(); rv.release();
            tv.release(); in.release(); rot.release();
        }
    }

    public final class Builder {
        private View base,second;
        private Capture candidate;
        private int misses;
        private long last;
        public String hint="Keep the doorway in view and slide the phone sideways.";
        public void reset() { base=null; second=null; candidate=null; misses=0; last=0; }
        public Capture observe(View v) {
            if (v.time<=last) return null;
            if (last!=0 && v.time-last>1_500_000_000L) reset();
            last=v.time;
            if (v.pixels.length<75) {
                hint="Include more fixed details, such as a sign and its surroundings.";
                base=null; candidate=null; second=null; return null;
            }
            if (base==null || v.time-base.time>15_000_000_000L ||
                norm(sub(pos(v.world),pos(base.world)))>.95 ||
                dot(axis(v.world,2),axis(base.world,2))<.72) {
                base=v; candidate=null; second=null; misses=0;
            }
            double[] delta=sub(pos(v.world),pos(base.world)),look=axis(base.world,2);
            double lateral=norm(sub(delta,scale(look,dot(delta,look))));
            if (candidate==null) {
                if (lateral<.16) {
                    hint="Slide your phone about 25 cm sideways. Keep the same area in view.";
                    return null;
                }
                candidate=build(base,v);
                if (candidate==null) {
                    hint="Keep nearby edges and signs in view. Slide back slowly.";
                    if (++misses>=5) { base=v; misses=0; }
                    return null;
                }
                second=v; misses=0;
                hint="Checking this view. Move a little back toward your starting position.";
                return null;
            }
            // Before offering Save, actually re-find this marker from another
            // viewpoint and compare against the independent ARCore measurement.
            if (norm(sub(pos(v.world),pos(second.world)))<.045 || norm(delta)<.045) return null;
            double[] found=estimate(candidate.model,v);
            if (found!=null && agrees(found,candidate.marker,.12,4)) return candidate;
            hint="Keep the same area visible and move slowly back.";
            if (++misses>=5) { base=v; second=null; candidate=null; misses=0; }
            return null;
        }
    }

    public static final class Consensus {
        private final List<double[]> poses=new ArrayList<>(),eyes=new ArrayList<>();
        private long last,first;
        public int count() { return poses.size(); }
        public void reset() { poses.clear(); eyes.clear(); last=first=0; }
        public double[] observe(long time, double[] eye, double[] marker) {
            if (time<=last || (last!=0 && time-last<100_000_000L)) return null;
            if (marker==null) {
                if (time-last>450_000_000L) reset();
                return null;
            }
            if (!poses.isEmpty() && (time-last>450_000_000L || time-first>3_000_000_000L ||
                !agrees(marker,poses.get(0),.10,3))) reset();
            if (poses.isEmpty()) first=time;
            last=time; poses.add(marker); eyes.add(eye);
            if (poses.size()<5 || time-first<500_000_000L) return null;
            double[] p=new double[3],z=new double[3];
            double baseline=0;
            for (int i=0;i<poses.size();i++) {
                p=add(p,pos(poses.get(i))); z=add(z,axis(poses.get(i),2));
                baseline=Math.max(baseline,norm(sub(eyes.get(i),eyes.get(0))));
            }
            if (baseline<.04) return null;
            double[] result=upright(scale(p,1.0/poses.size()),z);
            for (double[] pose:poses) if (!agrees(pose,result,.075,2.5)) return null;
            return result;
        }
    }

    /**
     * One frame, many places. The cheap pass counts shared pieces of ORB
     * descriptors. A high score only buys a geometric test, never a lock.
     * OpenCV and the voting state stay on the scanner's single worker.
     */
    public final class Search {
        private final List<Model> models;
        private final Consensus votes = new Consensus();
        private final BitSet words = new BitSet(8 * 65536);
        private int current = -1;
        private boolean ambiguous;
        private int checked;

        public Search(List<Model> models) {
            if (models.isEmpty()) throw new IllegalArgumentException("No saved entrances");
            this.models = new ArrayList<>(models);
        }
        public void reset() { current = -1; ambiguous = false; votes.reset(); }
        public int index() { return current; }
        public int count() { return votes.count(); }
        public boolean ambiguous() { return ambiguous; }
        public int checked() { return checked; }

        private int word(byte[] bytes, int i, int lane) {
            int at = i + 4 * lane;
            return (lane << 16) | ((bytes[at] & 255) << 8) | (bytes[at + 2] & 255);
        }
        private double score(Model m) {
            int matches = 0;
            for (int i = 0; i < m.first.length; i += 32) {
                int hits = 0;
                for (int lane = 0; lane < 8; lane++) {
                    if (words.get(word(m.first, i, lane)) ||
                        words.get(word(m.second, i, lane))) hits++;
                }
                // Isolated word collisions are common on repetitive signs.
                if (hits >= 2) matches += hits - 1;
            }
            return matches / Math.sqrt(m.size());
        }
        public double[] observe(View v) {
            checked = 0;
            ambiguous = false;
            if (v.pixels.length < 20) { reset(); return null; }
            int n = models.size();
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) order[i] = i;
            double[] scores = new double[n];
            if (n > 3) {
                words.clear();
                for (int i = 0; i < v.desc.length; i += 32)
                    for (int lane = 0; lane < 8; lane++) words.set(word(v.desc, i, lane));
                for (int i = 0; i < n; i++) scores[i] = score(models.get(i));
                Arrays.sort(order, (a, b) -> Double.compare(scores[b], scores[a]));
                if (scores[order[0]] == 0) { reset(); return null; }
                // Do not break a close four-way tie by file order.
                if (scores[order[3]] >= .85 * scores[order[0]]) {
                    reset(); ambiguous = true; return null;
                }
            }
            int candidate = -1;
            double[] pose = null;
            for (int i = 0; i < Math.min(3, n); i++) {
                checked++;
                double[] guess = estimate(models.get(order[i]), v);
                if (guess == null) continue;
                if (candidate != -1) {
                    reset(); ambiguous = true; return null;
                }
                candidate = order[i];
                pose = guess;
            }
            if (candidate < 0) {
                votes.observe(v.time, pos(v.world), null);
                if (votes.count() == 0) current = -1;
                return null;
            }
            // A weaker geometric winner must also stand clear of the
            // untested fourth result, even if the first place scored well.
            if (n > 3 && scores[order[3]] >= .85 * scores[candidate]) {
                reset(); ambiguous = true; return null;
            }
            if (candidate != current) { votes.reset(); current = candidate; }
            return votes.observe(v.time, pos(v.world), pose);
        }
    }

    public final class Reader {
        private final Model model;
        private final Consensus votes=new Consensus();
        public Reader(Model model) { this.model=model; }
        public void reset() { votes.reset(); }
        public int count() { return votes.count(); }
        public double[] observe(View v) { return votes.observe(v.time,pos(v.world),estimate(model,v)); }
    }
}
