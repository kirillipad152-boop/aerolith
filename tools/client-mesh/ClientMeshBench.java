package dev.aerolith;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.management.ManagementFactory;
import java.lang.reflect.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/** CPU-only audit of the actual extraction method. Prebuilt sections mean no GL or GPU timing here. */
@SuppressWarnings("unchecked")
public final class ClientMeshBench {
    static final Class<?> section;
    static final Class<CraftMesh> mesh = CraftMesh.class;
    static final Map<Object, CraftMesh> meshes;
    static final Constructor<CraftMesh> ctor;
    static final Constructor<?> sectionCtor;
    static final Field baked, stale, sections, madeIn, epoch;
    static volatile Object sink;
    static Field field(Class<?> c, String n) throws Exception {
        Field f=c.getDeclaredField(n); f.setAccessible(true); return f;
    }
    static {
        try {
            section=Class.forName("dev.aerolith.CraftMesh$Section");
            ctor=mesh.getDeclaredConstructor(CraftEntity.class); ctor.setAccessible(true);
            sectionCtor=section.getDeclaredConstructor(BlockPos.class); sectionCtor.setAccessible(true);
            meshes=(Map<Object,CraftMesh>)field(mesh,"MESHES").get(null);
            sections=field(mesh,"sections"); madeIn=field(mesh,"madeIn"); epoch=field(mesh,"epoch");
            stale=field(section,"stale"); baked=field(section,"geometry");
        }catch(Exception ex){throw new ExceptionInInitializerError(ex);}
    }
    static CraftMesh setup(int count) throws Exception {
        CraftMesh m=ctor.newInstance((CraftEntity)null);
        madeIn.setInt(m,epoch.getInt(null));
        var map=(Long2ObjectOpenHashMap<Object>)sections.get(m);
        for (int i=0;i<count;i++){
            var pos=new BlockPos((i%16)*16,(i/16)*16,0);
            Object section=sectionCtor.newInstance(pos);
            stale.setBoolean(section,false);
            ArrayList<CraftMesh.Geometry> g=new ArrayList<>();
            for(int j=0;j<1+i%3;j++) g.add(new CraftMesh.Geometry(pos.offset(0,j,0),null,List.of(),List.of()));
            baked.set(section,List.copyOf(g));
            map.put(SectionPos.asLong(pos),section);
        }
        meshes.put(null,m);
        return m;
    }
    public static void main(String[] args) throws Exception {
        var bean=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        for(int n : new int[]{1,16,256}){
            setup(n);
            var g=CraftMesh.extract(null,null); long hash=1;
            for(var item:g) hash=hash*31+item.offset().asLong();
            long expectedHash=switch(n) { case 1 -> 0x1fL; case 16 -> 0xd0809d51aeed90b5L; case 256 -> 0x7bca2e502cf36825L; default -> throw new AssertionError(); };
            if (hash!=expectedHash || g.size()!=2*n-1) throw new AssertionError("render-list membership or order changed at "+n);
            int nOps= n==1 ? 260000 : (n==16 ? 90000 : 9000);
            for(int i=0;i<Math.max(2000,nOps/4);i++) sink=CraftMesh.extract(null,null);
            double[] times=new double[7], bytes=new double[7];
            for(int rep=0;rep<7;rep++) {
                long alloc=bean.getCurrentThreadAllocatedBytes(), t=bean.getCurrentThreadCpuTime();
                for(int i=0;i<nOps;i++) sink=CraftMesh.extract(null,null);
                times[rep]=(bean.getCurrentThreadCpuTime()-t)/(double)nOps;
                bytes[rep]=(bean.getCurrentThreadAllocatedBytes()-alloc)/(double)nOps;
            }
            Arrays.sort(times);Arrays.sort(bytes);
            System.out.printf(Locale.ROOT,"sections=%d entries=%d orderHash=%016x CPU_ns/extract=%.2f bytes/extract=%.2f%n",n,g.size(),hash,times[3],bytes[3]);
        }
    }
}
