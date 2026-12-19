package harnessjoints;
import java.util.*;
import java.nio.file.*;
import java.util.stream.*;
import dev.aerolith.api.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.*;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod("jointharness") @EventBusSubscriber(modid="jointharness")
public final class Harness {
    static final Vec3 X=new Vec3(1,0,0), A=X.scale(.875), B=A.scale(-1);
    static final int N=32;
    static CraftHandle[] as=new CraftHandle[N],bs=new CraftHandle[N];
    static MechanicalJoints.Link[] links=new MechanicalJoints.Link[N];
    static double[] peak=new double[N];static int tick;
    static List<Double> samples=new ArrayList<>();
    static StringBuilder points=new StringBuilder("tick,min_hinge,max_hinge,min_travel,max_travel\n");
    static void check(boolean c,String m){if(!c)throw new AssertionError(m);}
    static CraftHandle cube(ServerLevel l,Vec3 p){return AerolithApi.createFromBlocks(l,Map.of(BlockPos.ZERO,Blocks.IRON_BLOCK.defaultBlockState()),p,null).orElseThrow();}
    @SubscribeEvent public static void tick(ServerTickEvent.Pre e) {
        var s=e.getServer();var l=s.overworld();try{
            if(tick==0){AerolithApi.setFlightEnvironment(l, FlightEnvironment.VACUUM);for(int x=-1;x<3;x++)for(int z=-1;z<3;z++)l.setChunkForced(x,z,true);}
            if(tick==80) {
                for(int i=0;i<N;i++){
                    Vec3 pos=new Vec3(2+(i%8)*4, -45, 2+(i/8)*4);
                    var a=as[i]=cube(l,pos);var b=bs[i]=cube(l,pos.add(1.75,0,0));
                    MechanicalJoints.Spec spec=(i%2==0)?MechanicalJoints.Hinge.limited(-.15,.3):new MechanicalJoints.Suspension(-.25,.30,50*a.mass(),7*a.mass());
                    check(MechanicalJoints.tryAttach(l,a,A,b,A,X,spec).status()==MechanicalJoints.Status.GAP_TOO_LARGE,"wrong gap handling");
                    var result=MechanicalJoints.tryAttach(l,a,A,b,B,X,spec);
                    check(result.status()==MechanicalJoints.Status.ATTACHED,"attach failed "+result);
                    links[i]=result.link().orElseThrow();
                    check(MechanicalJoints.isLinked(a)&&!AerolithApi.isDocked(a),"not a real joint");
                    check(MechanicalJoints.tryAttach(l,b,B,a,A,X,spec).status()==MechanicalJoints.Status.ALREADY_CONNECTED,"wrong duplicate handling");
                    if(i%2==0){var push=new Vec3(0,0,b.mass()*.4); check(b.applyImpulseAt(push,b.centerOfMass().add(0,.25,0))&&b.applyImpulseAt(push.scale(-1),b.centerOfMass().add(0,-.25,0)),"can't spin");}
                    else {check(a.setLinearVelocity(X.scale(-2))&&b.setLinearVelocity(X.scale(2)), "velocity rejected");}
                }
            }
            if(tick>80 && tick<=148){
                double minH=100,maxH=-100,minS=100,maxS=-100;
                for(int i=0;i<N;i++){
                    var a=as[i];var b=bs[i];
                    if(i%2==0){var q=a.orientation().conjugate(new org.joml.Quaternionf()).mul(b.orientation());double ang=2*Math.atan2(q.w<0?-q.x:q.x,Math.abs(q.w));peak[i]=Math.max(peak[i],ang);check(ang>-.19&&ang<.36,"hinge exceeded asymmetric stops: "+ang);
                        minH=Math.min(minH,ang);maxH=Math.max(maxH,ang);}
                    else{double travel=b.position().x-a.position().x-1.75;peak[i]=Math.max(peak[i],travel);check(travel>=-.28&&travel<=.33,"spring exceeded travel "+travel);minS=Math.min(minS,travel);maxS=Math.max(maxS,travel);}
                }
                points.append(tick-80).append(',').append(minH).append(',').append(maxH).append(',').append(minS).append(',').append(maxS).append('\n');
                long[] ts=s.getTickTimesNanos();samples.add(ts[Math.floorMod(s.getTickCount()-1,ts.length)]/1e6);
                if(tick==148){
                    for(int i=0;i<N;i++){
                        check(peak[i]>(i%2==0?.26:.06),"never moved, peak="+peak[i]);
                        if(i%2!=0)check(Math.abs(bs[i].position().x-as[i].position().x-1.75)<.015,"spring did not return");
                    }
                    for(int i=0;i<N;i++){
                        if(i%3==0)bs[i].setAnchored(true);
                        else if(i%3==1)check(links[i].release(),"release failed");
                        else bs[i].entity().discard();
                    }
                }
            }
            if(tick==153){
                for(int i=0;i<N;i++)check(!links[i].isEngaged()&&!links[i].release()&&!MechanicalJoints.isLinked(as[i]),"stale link "+i);
                samples.sort(Double::compare);
                String out="PASS real dedicated startup 32 pairs (16 limited hinges; 16 spring guides); 68 paced ticks; min_peak_hinge="+IntStream.range(0,N).filter(i->i%2==0).mapToDouble(i->peak[i]).min().orElseThrow()+" min_peak_spring="+IntStream.range(0,N).filter(i->i%2!=0).mapToDouble(i->peak[i]).min().orElseThrow()+"; release + anchor + removal, no stale links; overall tick median/p95 ms="+samples.get(34)+"/"+samples.get(64);
                System.out.println(out);Files.writeString(Path.of("joint-harness.txt"),out+"\n");Files.writeString(Path.of("joint-trajectory.csv"),points.toString());s.halt(false);
            }
            tick++;
        } catch(Throwable t) {t.printStackTrace();try{Files.writeString(Path.of("joint-harness.txt"),"FAIL "+t);}catch(Exception ignored){}s.halt(false);}
    }
}
