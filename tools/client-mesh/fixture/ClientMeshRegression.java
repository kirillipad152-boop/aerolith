package dev.aerolith;

import net.minecraft.core.*;
import it.unimi.dsi.fastutil.longs.*;

/** Mesh transitions with synthetic light samples and missing chunks, not a rendered world. */
public final class ClientMeshRegression {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
        System.out.println("PASS " + msg);
    }
    public static void main(String[] args) throws Exception {
        PlotLevel plot = new PlotLevel();
        CraftMesh mesh=ClientMeshBench.setup(2);
        var pending = ClientMeshBench.field(CraftMesh.class,"pendingBuild");
        var sections = (Long2ObjectOpenHashMap<?>)ClientMeshBench.sections.get(mesh);
        var before=CraftMesh.extract(null,plot);
        check(before.size()==3 && before==CraftMesh.extract(null,plot),"clean snapshot reused");
        CraftMesh.changed(null,new BlockPos(7,7,7));
        ClientMeshBench.field(CraftMesh.class,"spent").setLong(null,Long.MAX_VALUE);
        ClientMeshBench.field(CraftMesh.class,"built").setBoolean(null,true);
        check(CraftMesh.extract(null,plot)==before && pending.getBoolean(mesh),"deferred edit stays pending");
        CraftMesh.Events.frame(null);
        var after=CraftMesh.extract(null,plot);
        check(after.size()==2 && before.size()==3 && !pending.getBoolean(mesh),"edit rebakes while previous extracted state stays intact");
        check(after==CraftMesh.extract(null,plot),"empty chunk rebake settles");
        Object remaining=sections.get(SectionPos.asLong(1,0,0));
        ClientMeshBench.field(ClientMeshBench.section,"litCells").set(remaining,new long[]{42});
        ClientMeshBench.field(ClientMeshBench.section,"litAs").set(remaining,new int[]{-123456});
        var probe=CraftMesh.class.getDeclaredMethod("probeLight",PlotLevel.class,int.class);
        probe.setAccessible(true);
        ((net.minecraft.util.RandomSource)ClientMeshBench.field(CraftMesh.class, "probes").get(mesh)).setSeed(1729L);
        probe.invoke(mesh,plot,500);
        check(pending.getBoolean(mesh),"light probe reactivates clean mesh");
        CraftMesh.Events.frame(null);
        check(CraftMesh.extract(null,plot)==after && pending.getBoolean(mesh),"relight cooldown defers rebake");
        ClientMeshBench.field(CraftMesh.class,"ticks").setInt(null,10);
        check(CraftMesh.extract(null,plot).isEmpty() && after.size()==2 && !pending.getBoolean(mesh),"deferred relight rebuilds without mutating prior state");
        var arr=ClientMeshBench.field(CraftMesh.class,"probeSections");
        probe.invoke(mesh,plot,0);Object beforeArray=arr.get(mesh);
        probe.invoke(mesh,plot,0);
        check(beforeArray!=null && arr.get(mesh)==beforeArray,"probe population reused without changing membership");
        CraftMesh.changed(null,new BlockPos(15,15,15));
        check(sections.size()==8 && arr.get(mesh)==null,"boundary edit discovers all eight sections and invalidates probe population");
        probe.invoke(mesh,plot,0);
        check(((Object[])arr.get(mesh)).length==8,"probe population includes every added section");
    }
}
