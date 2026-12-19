package dev.aerolith.gas;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GasConnectedRouteTest {
    private static GasLayout.VolumePlan plan(boolean gate, int mirror, int dx, int dz, int[] probes) {
        return GasLayout.planVolume(List.of(new double[]{dx+.5, 8.5, dz+.5}), 0,-1,0, (x,y,z) -> {
            probes[0]++;
            x -= dx; z = (z - dz) * mirror;
            if (y > 4) return false;
            if (y < 1) return true;
            if (x == 0 && z == 0) return false;
            if (y > 3 || gate && x == 12 && z == 3) return true;
            // Main L, T branch and disconnected dead-end beyond a solid face.
            return !(z == 0 && x >= 0 && x <= 12 || x == 12 && z >= -13 && z <= 13
                    || x == 22 && z >= 4 && z <= 16);
        });
    }

    private static boolean covers(GasLayout.VolumePlan p, int x, int z) {
        return p.boxes().stream().anyMatch(b -> b.contains(x,1,z));
    }

    @Test void bendAndSplitReachOnlyConnectedLegsWithTranslationAndReflection() {
        for (int dx : new int[]{0,28_000_000}) for (int mirror : new int[]{-1,1}) {
            int dz = -dx / 2;
            int[] reads = {0};
            var open = plan(false,mirror,dx,dz,reads);
            assertTrue(covers(open,dx+12,dz+12*mirror));
            assertTrue(covers(open,dx+12,dz-12*mirror));
            assertFalse(covers(open,dx+22,dz+12*mirror));
            assertTrue(reads[0] < 3000, "bounded reads: " + reads[0]);
            assertTrue(open.bounds().cells() <= GasLayout.MAX_CELLS);
            assertTrue(open.boxes().size() <= 16);
            var closed = plan(true,mirror,dx,dz,new int[1]);
            assertFalse(covers(closed,dx+12,dz+12*mirror));
            assertTrue(covers(closed,dx+12,dz-12*mirror));
        }
    }

    @Test void reconnectingLoopStillReachesTheTerminalWithEitherOneOfTwoBranchesClosed() {
        for (int mask=0; mask<4; mask++) {
            final int closed = mask;
            var p = GasLayout.planVolume(List.of(new double[]{.5,6.5,.5}),0,-1,0,(x,y,z) -> {
                if (y<=0) return true;
                if (y>3 || x==0 && z==0) return false;
                if (y==3 || x==9 && (z==-2 && (closed&1)!=0 || z==2 && (closed&2)!=0)) return true;
                return !(z==0 && x>=0 && x<=6 || x==6 && Math.abs(z)<=2 ||
                        x>=6 && x<=12 && Math.abs(z)==2 || x==12 && z>=-2 && z<=12);
            });
            assertEquals(mask != 3, covers(p,12,10), "closed mask " + mask);
        }
    }

    @Test void fullyOpenSideChamberHasBoundedExploration() {
        int[] reads = {0};
        var p = GasLayout.planVolume(List.of(new double[]{.5,8.5,.5}), 0,-1,0,
                (x,y,z) -> { reads[0]++; return y <= 0 || y <= 4 && x < 0; });
        assertTrue(reads[0] < 4500, "terrain reads: " + reads[0]);
        assertTrue(p.bounds().cells() <= GasLayout.MAX_CELLS && p.boxes().size() <= 16);
        assertEquals(p,GasLayout.planVolume(List.of(new double[]{.5,8.5,.5}), 0,-1,0,
                (x,y,z) -> y <= 0 || y <= 4 && x < 0));
    }
    @Test void aWallStopsTracersEvenWhenBothSidesAreInTheVerySameGrid() {
        GasLayout.BlockProbe open = (x,y,z) -> passage(x,y,z,false);
        var p = GasLayout.planVolume(List.of(new double[]{.5,6.5,.5}), 0,-1,0,open);
        var b = p.bounds();
        assertTrue(p.boxes().stream().anyMatch(box -> box.contains(12,1,10)));
        for (boolean closed : new boolean[]{false,true}) {
            var d = new GasDomain(b.sizeX(),b.sizeY(),b.sizeZ());
            try (var grid = d.grid) {
                d.place(b.minX(),b.minY(),b.minZ());
                // Hold region and all unrelated settings identical; only the two wall voxels change.
                d.setWorldBoxes(p.boxes());
                grid.setAmbient(1.225f);
                for (int z=0; z<d.nz; z++) for (int y=0; y<d.ny; y++) for (int x=0; x<d.nx; x++) {
                    if (passage(x+b.minX(),y+b.minY(),z+b.minZ(),closed)) d.terrain[d.cell(x,y,z)] = 1;
                }
                d.commitSolids();
                double fume = 0, speed = 0;
                float[] v = new float[3];
                int x=12-b.minX(), y=1-b.minY(), z=10-b.minZ();
                for (int i=0; i<110; i++) {
                    d.inject(.5,6.5,.5,0,-1,0,.7,90,60,900,.1f);
                    d.step(.1f);
                    grid.velocity(x,y,z,v);
                    speed = Math.max(speed,v[2]);
                    fume = Math.max(fume,grid.fume(x,y,z));
                }
                if (closed) {
                    assertEquals(0, fume, 1e-6, "tracer leaked across a sealed wall");
                } else {
                    assertTrue(speed > 1 && fume > .01, "no flow down the far leg: "+speed+", "+fume);
                }
            }
        }
    }

    private static boolean passage(int x,int y,int z,boolean closed) {
        if (y<=0) return true;
        if (y>3 || x==0 && z==0) return false;
        if (x < -2 || x>14 || z < -2 || z>15) return false;
        if (y==3 || closed && x==12 && z==3) return true;
        return !(z==0 && x>=0 && x<=12 || x==12 && z>=0);
    }

}
