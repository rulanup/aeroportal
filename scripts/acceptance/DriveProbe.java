package railtest;
import com.simibubi.create.content.contraptions.actors.trainControls.*;
import com.simibubi.create.content.contraptions.glue.SuperGlueEntity;
import com.simibubi.create.content.trains.station.StationBlockEntity;
import com.simibubi.create.content.trains.entity.*;
import net.createmod.catnip.platform.CatnipServices;
import net.minecraft.nbt.*;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import java.util.List;
import com.aeroportal.AeroPortals;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.registry.ModBlocks;
import com.aeroportal.portal.PortalEndpoint;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.Create;
import com.simibubi.create.content.trains.track.*;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.*;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.joml.Vector3d;

@net.neoforged.fml.common.Mod("trainprobe")
@EventBusSubscriber(modid="trainprobe")
public class DriveProbe {
 static final String mode=System.getProperty("trainprobe");
 static final boolean curve=Boolean.getBoolean("drive.curve");
 static final boolean same=curve||Boolean.getBoolean("drive.same");
 static final int cars=same&&!curve?2:1;
 static final int Y=same?-60:94;
 static volatile boolean done;
 static int captured;
 static boolean enabled(){
  var root=java.nio.file.Path.of("").toAbsolutePath().normalize();
  return "drive013".equals(mode)&&root.endsWith("client")&&root.getParent().getParent().endsWith("build/verification");
 }
 static int t,finish,placed;
 static final BlockPos A=new BlockPos(-1,-60,1),B=new BlockPos(curve?21:17,Y,7);
 static ServerLevel l,n; static UUID pair;
 static void log(String s){System.out.println("DRIVE013 "+t+" "+s);}
 static void check(boolean b,String msg){if(!b)throw new AssertionError(msg);}
 static PortalEndpoint door(ServerLevel w,BlockPos low,Direction span,Direction out){
  for(int i=0;i<=6;i++)for(int j=0;j<=6;j++)if(i==0||i==6||j==0||j==6)
   w.setBlockAndUpdate(low.relative(span,i).above(j),ModBlocks.PORTAL_FRAME.get().defaultBlockState());
  BlockPos eye=low.relative(span,3).above(3).relative(out,4);
  return PortalFrameBlock.geometryFor(w.dimension(),low,low.relative(span,6).above(6),new Vector3d(eye.getX(),eye.getY(),eye.getZ()),Vec3.atLowerCornerOf(out.getOpposite().getNormal())).endpoint(w);
 }
 static final BlockPos end=A.offset(10,0,-10);
 // Same geometry as the oblique GameTest. Physical approaches and both endpoints
 // use the track item. Install the uncut Bezier via Create's track entities.
 static void createCurve(ServerPlayer p){
  p.teleportTo(9.5,Y,-7.5);
  l.setBlockAndUpdate(end.below(),Blocks.STONE.defaultBlockState());
  place(p,end,Direction.EAST);
  for(var pos:List.of(A,end))l.setBlockAndUpdate(pos,l.getBlockState(pos).setValue(TrackBlock.HAS_BE,true));
  var u=new Vec3(0,1,0);
  var original=new BezierConnection(net.createmod.catnip.data.Couple.create(A,end),
   net.createmod.catnip.data.Couple.create(new Vec3(-.5,Y,1),new Vec3(9,Y,-8.5)),
   net.createmod.catnip.data.Couple.create(new Vec3(0,0,-1),new Vec3(-1,0,0)),
   net.createmod.catnip.data.Couple.create(u,u),true,false,TrackMaterial.ANDESITE);
  ((TrackBlockEntity)l.getBlockEntity(A)).addConnection(original);
  ((TrackBlockEntity)l.getBlockEntity(end)).addConnection(original.secondary());
 }
 static void curvePair(){
  for(int i=-1;i<=16;i++)for(int j=-1;j<=6;j++)if(i==-1||i==16||j==-1||j==6){
   l.setBlockAndUpdate(new BlockPos(-1+i,Y+j,-4),ModBlocks.PORTAL_FRAME.get().defaultBlockState());
   n.setBlockAndUpdate(new BlockPos(16,Y+j,12-i),ModBlocks.PORTAL_FRAME.get().defaultBlockState());
  }
  var up=new Vector3d(0,1,0);
  var a=PortalEndpoint.world(new Vector3d(-1,Y,-3.5),new Vector3d(1,0,0),up,16,6);
  var b=PortalEndpoint.world(new Vector3d(16.5,Y,13),new Vector3d(0,0,-1),up,16,6);
  pair=AeroPortals.links().createPair(a,b,l.dimension(),n.dimension()).pairId();
  log("new oblique curve pair="+pair);
 }
 static void verifyCurve(){
  var pos=new com.simibubi.create.content.trains.graph.TrackNodeLocation(new Vec3(-.5,Y,1)).in(l);
  var graph=Create.RAILWAYS.getGraph(l,pos);
  var left=graph.getConnectionsFrom(graph.locateNode(pos)).values().stream().filter(edge->edge.isTurn()).findFirst().orElseThrow();
  check(Math.abs(left.getPosition(graph,1).z+3.5)<1e-6,"curve contact");
  var hop=graph.getConnectionsFrom(left.node2).values().stream().filter(edge->edge.isInterDimensional()).findFirst().orElseThrow();
  check(hop.getLength()==0&&Math.abs(hop.node2.getLocation().getLocation().x-16.5)<1e-6,"curve hop");
  log("curve graph placed="+placed+" start="+left.getPosition(graph,1)+" exit="+hop.node2.getLocation().getLocation());
 }
 static void pair(){
  var a=door(l,new BlockPos(-3,-61,0),Direction.EAST,Direction.SOUTH);
  var b=door(n,new BlockPos(16,Y-1,5),Direction.SOUTH,Direction.EAST);
  pair=AeroPortals.links().createPair(a,b,l.dimension(),n.dimension()).pairId();
  log("pair="+pair+" source="+a.localOrigin()+" target="+b.localOrigin());
 }
 static void place(ServerPlayer p,BlockPos pos,Direction dir){
  var world=p.serverLevel();
  check(world.getBlockState(pos).isAir(),"not fresh "+pos);
  p.setYRot(dir.toYRot());p.setXRot(45);
  var held=new ItemStack(AllBlocks.TRACK.get().asItem(),32);
  p.setItemInHand(InteractionHand.MAIN_HAND,held);
  var hit=new BlockHitResult(Vec3.atBottomCenterOf(pos),Direction.UP,pos.below(),false);
  var result=p.gameMode.useItemOn(p,world,held,InteractionHand.MAIN_HAND,hit);
  var state=world.getBlockState(pos);
  check(result.consumesAction()&&state.getBlock() instanceof TrackBlock,"track placement "+pos+" "+result+" "+state);
  check(state.getValue(TrackBlock.SHAPE)==(dir.getAxis()==Direction.Axis.Z?TrackShape.ZO:TrackShape.XO),"wrong axis "+state);
  placed++;
 }
 static boolean bound(ServerLevel from,BlockPos pos,ServerLevel to,BlockPos target,Direction dir){
  return from.getBlockEntity(pos) instanceof TrackBlockEntity track&&track.boundLocation!=null
   &&track.boundLocation.getFirst().equals(to.dimension())&&track.boundLocation.getSecond().equals(target)
   &&from.getBlockState(pos).getValue(TrackBlock.SHAPE)==TrackShape.asPortal(dir);
 }
 static int edges(ServerLevel from,BlockPos a,ServerLevel to,BlockPos b){
  int count=0;
  for(var graph:Create.RAILWAYS.trackNetworks.values())for(var pos:graph.getNodes()){
   if(!pos.dimension.equals(from.dimension())||pos.getLocation().distanceToSqr(Vec3.atCenterOf(a))>2)continue;
   for(var e:graph.getConnectionsFrom(graph.locateNode(pos)).values()){
    var dst=e.node2.getLocation();
    if(e.isInterDimensional()&&dst.dimension.equals(to.dimension())&&dst.getLocation().distanceToSqr(Vec3.atCenterOf(b))<=2)count++;
   }
  }
  return count;
 }
 static void report(BlockPos a,BlockPos b,boolean expected){
  boolean f=bound(l,a,n,b,Direction.NORTH),r=bound(n,b,l,a,Direction.WEST);
  int forward=edges(l,a,n,b),reverse=edges(n,b,l,a);
  log("item placements="+placed+" "+a+"="+l.getBlockState(a)+" "+b+"="+n.getBlockState(b)+" bound="+f+"/"+r+" graph="+forward+"/"+reverse);
  check(f==expected&&r==expected&&forward==(expected?1:0)&&reverse==(expected?1:0),"portal binding or graph mismatch");
 }
 static final BlockPos stationPos=A.south(12).east(2);
 static StationBlockEntity station;
 static Train train;
 static volatile int pedal=-1,stage,ride=-1,initialId=-1,controlId=-1;
 static volatile BlockPos controls;
 static volatile boolean release,walk;
 static int changed;
 static boolean crossed,back;
 static boolean reject;
 @SubscribeEvent public static void rejectJoin(net.neoforged.neoforge.event.entity.EntityJoinLevelEvent event) {
  if(reject&&event.getLevel()==n&&event.getEntity() instanceof CarriageContraptionEntity){
   event.setCanceled(true);log("injected registration veto");
  }
 }
 // Independent negative cases, only after a real drive, dismount and on-foot crossing.
 static void recovery(ServerPlayer p)throws Exception{
  var failed=new Carriage(new CarriageBogey(AllBlocks.SMALL_BOGEY.get(),false,new CompoundTag()),null,0);
  new Train(UUID.randomUUID(),p.getUUID(),null,List.of(failed),List.of(),false,0);
  var side=failed.getDimensional(n);var v=p.position();
  side.positionAnchor=v;side.rotationAnchors.set(true,v);side.rotationAnchors.set(false,v.add(0,0,1));
  var data=new CarriageContraption(Direction.SOUTH);
  data.bounds=new AABB(BlockPos.ZERO);data.anchor=BlockPos.ZERO;
  data.getSeats().add(BlockPos.ZERO);
  data.getBlocks().put(BlockPos.ZERO,new net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo(BlockPos.ZERO,Blocks.IRON_BLOCK.defaultBlockState(),null));
  var candidate=CarriageContraptionEntity.create(n,data);failed.storage.initialize();candidate.setCarriage(failed);
  var encode=Carriage.class.getDeclaredMethod("serialize",net.minecraft.world.entity.Entity.class);
  encode.setAccessible(true);encode.invoke(failed,candidate);
  var field=Carriage.class.getDeclaredField("serialisedPassengers");field.setAccessible(true);
  @SuppressWarnings("unchecked")
  var pending=(java.util.Map<Integer,CompoundTag>) field.get(failed);
  CompoundTag seat=new CompoundTag();seat.putUUID("PlayerPassenger",p.getUUID());pending.put(0,seat);
  pending.put(1,new CompoundTag());
  var make=side.getClass().getDeclaredMethod("createEntity",Level.class,boolean.class);
  make.setAccessible(true);reject=true;
  try{make.invoke(side,n,false);}finally{reject=false;}
  check(side.entity.get()==null&&!p.isPassenger()&&!pending.containsKey(0)&&pending.containsKey(1),"registration veto cleanup");
  log("registration veto cleanup passed");
  candidate.moveTo(v);candidate.addSittingPassenger(p,0);check(p.getVehicle()==candidate,"stale mount injection");
 }
 static void mount(ServerPlayer p) {
  var c=train.carriages.getFirst().getDimensional(l).entity.get();
  check(c!=null&&l.getEntity(c.getUUID())==c,"station spawned carriage");
  var cc=c.getContraption();
  check(cc.getSeats().size()==1,"missing seat");
  controls=cc.getBlocks().entrySet().stream().filter(e->e.getValue().state().is(AllBlocks.TRAIN_CONTROLS.get())).findFirst().orElseThrow().getKey();
  p.setItemInHand(InteractionHand.MAIN_HAND,ItemStack.EMPTY);
  c.addSittingPassenger(p,0);
  check(p.getVehicle()==c,"mount rejected");
  check(new ControlsInteractionBehaviour().handlePlayerInteraction(p,InteractionHand.MAIN_HAND,controls,c),"driver denied");
  initialId=c.getId();
  log("SEATED "+initialId+" control="+controls+" at "+p.position());
 }
 static void railcar(ServerPlayer p) {
  var dir=station.getAssemblyDirection();
  log("assembly "+dir+" station="+(station.getStation()!=null));
  check(dir==Direction.SOUTH&&station.getStation()!=null&&station.enterAssemblyMode(p),"station not ready");
  for(int j=0;j<cars;j++){
  var nose=A.south(13+9*j);
  for(int i:new int[]{0,5}){
   var pos=nose.south(i);
   var bogey=AllBlocks.TRACK.get().getBogeyAnchor(l,pos,l.getBlockState(pos));
   l.setBlockAndUpdate(pos.above(),bogey);
  }
  for(int i=0;i<=5;i++)l.setBlockAndUpdate(nose.south(i).above(2),Blocks.IRON_BLOCK.defaultBlockState());
  l.setBlockAndUpdate(nose.south(1).above(3),AllBlocks.TRAIN_CONTROLS.getDefaultState().setValue(BlockStateProperties.HORIZONTAL_FACING,Direction.SOUTH));
  var seat=net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(net.minecraft.resources.ResourceLocation.parse("create:red_seat"));
  l.setBlockAndUpdate(nose.south(2).above(3),seat.defaultBlockState());
  var glue=new SuperGlueEntity(l,new AABB(nose.above()).minmax(new AABB(nose.south(5).above(3))).deflate(.05));
  check(l.addFreshEntity(glue),"glue rejected");
  }
 }
 static void state(ServerPlayer p){
  log("stage="+stage+" dim="+p.level().dimension().location()+" pos="+p.position()+" speed="+(train==null?0:train.speed)+" clientRide="+ride+" controls="+controlId+" serverRide="+(p.isPassenger()?p.getVehicle().getId():-1));
 }
 static void next(int s,ServerPlayer p){stage=s;changed=t;state(p);}
 @SubscribeEvent public static void tick(ServerTickEvent.Post event){
  if(done||!enabled()||event.getServer().isDedicatedServer()||event.getServer().getPlayerList().getPlayers().size()!=1)return;
  if(!event.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).toAbsolutePath().normalize().equals(java.nio.file.Path.of("saves/lab").toAbsolutePath().normalize()))return;
  var p=event.getServer().getPlayerList().getPlayers().getFirst();
  try{
   t++;
   if(t==10){
    l=p.serverLevel();n=same?l:event.getServer().getLevel(Level.NETHER);
    for(int z=0;z<=2;z++)l.setChunkForced(-1,z,true);
    for(int x=1;x<=3;x++)n.setChunkForced(x,0,true);
    for(int x=15;x<=50;x++)for(int z=4;z<=12;z++)for(int y=Y-1;y<=Y+6;y++)
     n.setBlock(new BlockPos(x,y,z),(y==Y-1?Blocks.STONE:Blocks.AIR).defaultBlockState(),2);
    for(int x=-3;x<=3;x++)for(int z=0;z<=34;z++)l.setBlockAndUpdate(new BlockPos(x,-61,z),Blocks.STONE.defaultBlockState());
    check(l.getBlockState(A).isAir()&&n.getBlockState(B).isAir()&&edges(l,A,n,B)==0,"empty scene");
    if(curve){for(int z=-1;z<=2;z++)for(int x=0;x<=1;x++)l.setChunkForced(x,z,true);}else pair();p.teleportTo(-1.5,-60,3.5);
   }
   if(t==45){
    for(int i=30;i>=0;i--){
     if(i%5==0)p.teleportTo(-1.5,-60,i+1.5);
     place(p,A.south(i),Direction.NORTH);
    }
   }
   if(t==70){if(curve)createCurve(p);else report(A,B,true);p.teleportTo(n,18.5,Y,8.5,90,0);}
   if(t==104){
    for(int i=curve?0:1;i<=30;i++){
     if(curve){var pos=B.south(i);if(i%5==0)p.teleportTo(20.5,Y,pos.getZ()+.5);n.setBlockAndUpdate(pos.below(),Blocks.STONE.defaultBlockState());place(p,pos,Direction.SOUTH);continue;}
     if(i%5==1)p.teleportTo(17.5+i,Y,8.5);
     place(p,B.east(i),Direction.WEST);
    }
   }
   if(t==130){
    if(curve)curvePair();else report(A,B,true);
    p.teleportTo(l,1.5,-60,16.5,180,0);
   }
   if(t==153){
    if(curve)verifyCurve();
    l.setBlockAndUpdate(stationPos,AllBlocks.TRACK_STATION.getDefaultState());
    station=(StationBlockEntity)l.getBlockEntity(stationPos);
    var tag=new CompoundTag();
    tag.put("TargetTrack",NbtUtils.writeBlockPos(A.south(12).subtract(stationPos)));
    tag.putBoolean("TargetDirection",true); tag.putBoolean("Ortho",true);
    station.edgePoint.read(tag,l.registryAccess(),false);
    station.setChanged();station.sendData();
   }
   if(t==190)railcar(p);
   if(t==206){
    station.assemble(p.getUUID());
    var err=StationBlockEntity.class.getDeclaredField("lastException");err.setAccessible(true);
    check(!Create.RAILWAYS.trains.isEmpty(),"assembly failed "+err.get(station));
    train=Create.RAILWAYS.trains.values().iterator().next();station.exitAssemblyMode();
    check(train.carriages.size()==cars,"carriage count");train.throttle=.32;
    log("ASSEMBLED by station "+train.id+" cars="+train.carriages.size());
   }
   if(t==241){mount(p);next(1,p);}
   if(t<242)return;
   if(t%80==0)state(p);
   check(!train.derailed,"derailed");
   if(stage<8&&p.getVehicle() instanceof CarriageContraptionEntity car)check(car.isAlive()&&car.hasPassenger(p)&&p.serverLevel().getEntity(car.getUUID())==car&&p.serverLevel().getEntity(car.getId())==car,"ghost");
   if(stage==1&&ride==initialId&&controlId==initialId){pedal=0;next(2,p);}
   if(stage==2&&p.level()==n&&p.getVehicle()!=null&&ride==p.getVehicle().getId()&&controlId==ride&&(curve?p.getX()>20&&p.getZ()>14:p.getX()>25)){
    crossed=true;pedal=1;next(3,p);
   }
   if(stage==3&&p.level()==l&&p.getVehicle()!=null&&ride==p.getVehicle().getId()&&controlId==ride&&p.getX()<2&&p.getZ()>9){
    back=true;pedal=-1;next(4,p);
   }
   if(stage==4&&Math.abs(train.speed)<.01&&t-changed>12){
    release=true;next(5,p);
   }
   if(stage==5&&!p.isPassenger()&&ride==-1){
    release=false;
    check(train.carriages.getFirst().getDimensional(l).entity.get().getPassengers().isEmpty(),"carriage still has passenger");
    log("DISMOUNT confirmed");next(6,p);
   }
   if(stage==6&&t-changed==25){p.teleportTo(l,curve?11.5:1.5,-60,curve?-1:3,180,0);}
   if(stage==6&&t-changed==50){walk=true;}
   if(stage==6&&p.level()==n&&p.getX()>17&&!p.isPassenger()){
    walk=false;next(7,p);
   }
   if(stage==7&&t-changed>=35){check(crossed&&back&&ride==-1,"return");log("PASS forward reverse dismount walk");
    if(same)done=true;else{recovery(p);next(8,p);}}
   if(stage==8&&t-changed>40){check(ride==-1&&!p.isPassenger()&&p.canUsePortal(false),"orphan");log("PASS automatic stale rider recovery");done=true;}
   check(t-changed<620&&t<1580,"timeout stage="+stage);
  }catch(Throwable e){state(p);log("FAIL "+e);e.printStackTrace();done=true;}
 }
 static int last=-1;
 static boolean started,stopped;
 @SubscribeEvent public static void client(ClientTickEvent.Post e){
  if(!enabled())return;
  var mc=Minecraft.getInstance();
  if(mc.player!=null){
   var v=mc.player.getVehicle();ride=v==null?-1:v.getId();
   if(!started&&initialId>0&&ride==initialId&&v instanceof CarriageContraptionEntity car){
    ControlsHandler.startControlling(car,controls);started=true;
   }
   var active=ControlsHandler.getContraption();
   controlId=active==null?-1:active.getId();
   if(active!=null&&ride==controlId&&controls!=null){
    if(pedal!=last&&last>=0)CatnipServices.NETWORK.sendToServer(new ControlsInputPacket(List.of(last),false,ride,controls,false));
    last=pedal;
    if(last>=0)CatnipServices.NETWORK.sendToServer(new ControlsInputPacket(List.of(last),true,ride,controls,false));
    if(release&&!stopped){
     CatnipServices.NETWORK.sendToServer(new ControlsInputPacket(List.of(),false,ride,controls,true));
     ControlsHandler.stopControlling();stopped=true;
    }
   }
   if((stage==2||stage==3||stage==4||stage==7)&&stage!=captured&&mc.screen==null){
    captured=stage;
    net.minecraft.client.Screenshot.grab(mc.gameDirectory,"drive-"+stage+".png",mc.getMainRenderTarget(),ignored->{});
   }
   if(stage>=5)mc.options.keyShift.setDown(release);
   if(stage>=6)mc.options.keyUp.setDown(walk&&mc.player.level().dimension()==Level.OVERWORLD&&mc.player.getX()<17);
  }
  if(done&&++finish==20)mc.stop();
 }
}