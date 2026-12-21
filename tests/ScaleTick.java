package isolated;
import cpw.mods.fml.common.*;
import cpw.mods.fml.common.event.*;
import cpw.mods.fml.common.eventhandler.*;
import cpw.mods.fml.common.gameevent.TickEvent;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.inventory.*;
import java.util.*;
import java.io.*;
import java.nio.file.*;
@Mod(modid="scaletick",name="ScaleTick",version="1")
public final class ScaleTick {
    @Mod.EventHandler public void init(FMLInitializationEvent e) throws Exception {
        Class<?> manager=Class.forName("net.minecraftforge.common.ForgeChunkManager");
        Class<?> cb=Class.forName(manager.getName()+"$LoadingCallback");
        manager.getMethod("setForcedChunkLoadingCallback", Object.class, cb).invoke(null,this,java.lang.reflect.Proxy.newProxyInstance(cb.getClassLoader(), new Class[]{cb},(p,m,a)->null));
  }

    int step, saves, mutations;
    long start,wall;
    PrintWriter out;
    List<World> worlds=new ArrayList<>();
    boolean restore;
    @Mod.EventHandler public void start(FMLServerStartedEvent e) throws Exception {
        Path here=Paths.get("").toRealPath();
        if(!here.getParent().getFileName().toString().startsWith("scale-") ||
           !Files.exists(here.resolve("../ready")))throw new Error("not lab");
        restore=here.getFileName().toString().equals("restore");
        out=new PrintWriter(new FileWriter(restore?"../restore.csv":"../ticks.csv"));
        FMLCommonHandler.instance().bus().register(this);
    }
    @SubscribeEvent(priority=EventPriority.HIGHEST) public void tick(TickEvent.ServerTickEvent event) throws Exception {
        if(event.phase==TickEvent.Phase.START) {
            start=System.nanoTime();wall=System.currentTimeMillis();
            if(++step==12) {
                for(World w:Bukkit.getWorlds())if(w.getName().startsWith("PERSONAL_DIM_"))worlds.add(w);
                for(World w:worlds) {
                    int dim=Integer.parseInt(w.getName().substring("PERSONAL_DIM_".length()));
                    Class<?> dm=Class.forName("net.minecraftforge.common.DimensionManager");
                    Class<?> manager=Class.forName("net.minecraftforge.common.ForgeChunkManager");
                    Class<?> type=Class.forName(manager.getName()+"$Type");
                    Class<?> tk=Class.forName(manager.getName()+"$Ticket");
                    Class<?> cc=Class.forName("net.minecraft.world.ChunkCoordIntPair");
                    Object h=dm.getMethod("getWorld",int.class).invoke(null,dim);
                    Object ticket=manager.getMethod("requestTicket",Object.class,Class.forName("net.minecraft.world.World"),type).invoke(null,this,h,type.getField("NORMAL").get(null));
                    if(ticket==null)throw new AssertionError(dim);
                    manager.getMethod("forceChunk",tk,cc).invoke(null,ticket,cc.getConstructor(int.class,int.class).newInstance(0,0));

                }
                World w=Bukkit.getWorld("PERSONAL_DIM_1100");
                Block b=w.getBlockAt(9,88,9);
                if(restore) {
                    ItemStack item=((Chest)b.getState()).getBlockInventory().getItem(0);
                    if(item.getType()!=Material.DIAMOND || item.getAmount()!=37)throw new Error("inventory");
                    int furnaces=0;
                    for(BlockState state:w.getChunkAt(0,0).getTileEntities())if(state.getType()==Material.FURNACE)furnaces++;
                    if(furnaces<64 || !w.loadChunk(64,0,false) || w.getBlockAt(1024,5,0).getType()==Material.AIR)throw new Error("terrain");
                    System.out.println("RESTORED diamonds=37 furnaces="+furnaces+" terrain="+w.getBlockAt(1024,5,0).getType());
                } else {
                    b.setType(Material.CHEST);
                    ((Chest)b.getState()).getBlockInventory().setItem(0,new ItemStack(Material.DIAMOND,37));
                    w.save();
                    System.out.println("LOAD_READY worlds="+worlds.size());
                }
            }
            if(step>12 && !restore) {
                for(int i=0;i<8;i++){
                    World w=worlds.get((step*8+i)%worlds.size());
                    Block b=w.getBlockAt(10,87,10);
                    b.setType(b.getType()==Material.STONE?Material.DIRT:Material.STONE);
                    mutations++;
                }
                if(step%5==0) {
                    World w=worlds.get((step/5)%worlds.size());
                    if(w.isAutoSave()){ w.save(); saves++; }
                }
                if(Files.exists(Paths.get("../slow")))java.util.concurrent.locks.LockSupport.parkNanos(74000000L);
                if(Files.exists(Paths.get("../erase"))) {
                    Block b=Bukkit.getWorld("PERSONAL_DIM_1100").getBlockAt(9,88,9);
                    if(b.getType()==Material.CHEST){
                        ((Chest)b.getState()).getBlockInventory().clear();
                        b.setType(Material.AIR); b.getWorld().save();
                        System.out.println("ERASED "+b.getType());
                    }
                }
            }
        } else {
            out.println(wall+","+start+","+(System.nanoTime()-start)+","+saves+","+mutations);
            if(step%10==0)out.flush();
        }
    }
}
