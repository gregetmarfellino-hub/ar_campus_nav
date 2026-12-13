package com.example.ar_campus_nav;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import static com.example.ar_campus_nav.EntranceScene.*;

/** Render two textured panels at different depths and run the production matcher. */
public final class EntranceSceneTest {
    static EntranceScene vision;
    static final int W=640,H=480;
    static final double[] OTHER={0,0,1,4, 0,1,0,1.7, -1,0,0,-3};
    static final double[] HOME={1,0,0,0, 0,1,0,0, 0,0,1,0};
    static long time=1_000_000_000L;
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }

    static byte[] texture(long seed) {
        byte[] result=new byte[1024*1024];
        Random random=new Random(seed);
        Arrays.fill(result,(byte)175);
        for(int i=0;i<12000;i++) {
            int x=random.nextInt(980),y=random.nextInt(980);
            int w=3+random.nextInt(30),h=3+random.nextInt(30);
            byte color=(byte)random.nextInt(256);
            for(int j=y;j<y+h;j++) Arrays.fill(result,1024*j+x,1024*j+x+w,color);
        }
        return result;
    }
    static final byte[] door=texture(45),other=texture(224);
    static View view(double x,double[] session,double focal,byte[] texture) {
        byte[] gray=new byte[W*H];
        for(int v=0;v<H;v++) for(int u=0;u<W;u++) {
            double rx=(u-320)/focal,ry=(v-240)/focal;
            double z=x+1.8*rx<0?1.8:2.7;
            int a=(int)Math.floor(512+(x+rx*z)*290);
            int b=(int)Math.floor(512+ry*z*290);
            if(texture!=null) gray[v*W+u]=texture[(a&1023)+1024*(b&1023)];
        }
        double[] camera={1,0,0,x,0,-1,0,0,0,0,-1,0};
        return vision.extract(gray,W,H,focal,focal,320,240,compose(session,camera),time+=200_000_000L);
    }
    static void reject(byte[] data) {
        try { Model.decode(data); throw new AssertionError("accepted corrupt model"); }
        catch(IllegalArgumentException expected) { }
    }
    public static void main(String[] args) {
        nu.pattern.OpenCV.loadLocally();
        vision=new EntranceScene();
        EntranceScene.Builder b=vision.new Builder();
        check(b.observe(view(0,HOME,560,null))==null,"blank capture");
        check(b.observe(view(0,HOME,560,door))==null,"first frame");
        check(b.observe(view(.01,HOME,560,door))==null,"no parallax");
        check(b.observe(view(.24,HOME,560,door))==null,"must verify independently");
        check(b.observe(view(.24,HOME,560,door))==null,"duplicate viewpoint");
        Capture capture=b.observe(view(.12,HOME,560,door));
        check(capture!=null,"third view did not verify: "+b.hint);
        byte[] bytes=capture.model.encode();
        Model saved=Model.decode(bytes);
        check(Arrays.equals(bytes,saved.encode()),"round trip");
        reject(Arrays.copyOf(bytes,bytes.length-1));
        reject(ByteBuffer.wrap(bytes.clone()).putInt(4,Integer.MAX_VALUE).array());
        reject(ByteBuffer.wrap(bytes.clone()).putFloat(8,Float.NaN).array());
        reject(ByteBuffer.wrap(bytes.clone()).putInt(0,0).array());
        System.out.println("Capture, third view and model validation passed ("+
            saved.size()+" points, "+bytes.length+" bytes).");
        EntranceScene.Reader r=vision.new Reader(saved);
        for(int i=0;i<8;i++)
            check(r.observe(view(.02*i,OTHER,590,other))==null,"unrelated scene locked");
        check(r.count()==0,"unrelated view retained");
        for(int i=0;i<6;i++)
            check(r.observe(view(.08,OTHER,590,door))==null,"stationary lock");
        check(r.count()>0,"positive control for stationary rejection");
        for(int i=0;i<3;i++) check(r.observe(view(.08,OTHER,590,null))==null,"blank locked");
        check(r.count()==0,"prolonged loss must clear votes");
        double[] recovered=null;
        for(int i=0;i<9 && recovered==null;i++) {
            recovered=r.observe(view(.045+i*.018,OTHER,590,door));
            if(i<4) check(recovered==null,"single-frame or premature lock");
        }
        check(recovered!=null,"visitor did not lock");
        double[] expected=compose(OTHER,capture.marker);
        check(agrees(expected,recovered,.07,2),"wrong position or yaw");
        System.out.printf("Changed intrinsics and world frame passed. Synthetic error %.1f cm, %.2f degrees.%n",
            norm(sub(pos(expected),pos(recovered)))*100,
            Math.toDegrees(Math.acos(Math.min(1,dot(axis(expected,2),axis(recovered,2))))));
        r.reset();
        check(r.count()==0,"reset");
        Consensus c=new Consensus();
        for(int i=0;i<7;i++) {
            check(c.observe(time+=200_000_000L,new double[]{i*.02,0,0},
                i%2==0?HOME:OTHER)==null,"conflicting locations locked");
        }
        System.out.println("Blank, unrelated, stationary and conflicting evidence rejected.");
        Model alternate=vision.build(view(0,HOME,560,other),view(.24,HOME,560,other)).model;
        EntranceScene.Search find=vision.new Search(Arrays.asList(alternate, saved));
        for(int i=0;i<8;i++) {
            check(find.observe(view(.04+.012*i,OTHER,590,i%2==0?door:other))==null,
                    "votes pooled across places");
        }
        find.reset();
        for(int i=0;i<7;i++)
            check(find.observe(view(.08,OTHER,590,door))==null,"stationary Find Me lock");
        find.reset();
        for(int i=0;i<6;i++)
            check(find.observe(view(.05+.015*i,OTHER,590,texture(754)))==null,"unmapped place locked");
        for(int slot=0;slot<2;slot++) {
            find.reset();
            double[] lock=null;
            for(int i=0;i<9 && lock==null;i++)
                lock=find.observe(view(.045+.018*i,OTHER,590,slot==0?other:door));
            check(lock!=null && find.index()==slot,"wrong checkpoint after reversal");
            if(slot==1) check(agrees(expected,lock,.07,2),"Find Me changed position or yaw");
        }
        EntranceScene.Search twins=vision.new Search(Arrays.asList(saved,Model.decode(bytes)));
        for(int i=0;i<7;i++)
            check(twins.observe(view(.045+.018*i,OTHER,590,door))==null,"identical floors guessed");
        check(twins.ambiguous() && twins.count()==0, "ambiguity was hidden");
        EntranceScene.Search many=vision.new Search(Arrays.asList(alternate,alternate,alternate,
                alternate,alternate,alternate,alternate,alternate,saved));
        double[] found=null;
        for(int i=0;i<9 && found==null;i++) {
            found=many.observe(view(.045+.018*i,OTHER,590,door));
            check(many.checked()<=3,"unbounded geometric search");
        }
        check(found!=null && many.index()==8,"shortlist lost correct place");
        check(many.observe(view(.045,OTHER,590,other))==null && many.ambiguous(),"file-order tie");
        System.out.println("Find Me passed two starts, conflicting frames, unknown and duplicate views, and nine-place search.");
    }
}
