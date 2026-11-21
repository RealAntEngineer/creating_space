package com.rae.creatingspace.content.rocket;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import com.rae.creatingspace.CreatingSpace;
import com.rae.creatingspace.configs.CSConfigs;
import com.rae.creatingspace.content.planets.CSDimensionUtil;
import com.rae.creatingspace.content.rocket.contraption.RocketContraption;
import com.rae.creatingspace.content.rocket.network.RocketContraptionUpdatePacket;
import com.rae.creatingspace.content.rocket.squedule.RocketPath;
import com.rae.creatingspace.content.rocket.squedule.RocketScheduleRuntime;
import com.rae.creatingspace.init.EntityDataSerializersInit;
import com.rae.creatingspace.init.ingameobject.EntityInit;
import com.rae.creatingspace.legacy.utilities.CSNBTUtil;
import com.rae.creatingspace.legacy.utilities.data.FlightDataHelper;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import com.simibubi.create.content.contraptions.ContraptionCollider;
import com.simibubi.create.content.contraptions.StructureTransform;
import com.simibubi.create.content.contraptions.TranslatingContraption;
import com.simibubi.create.foundation.utility.ServerSpeedProvider;
import io.netty.buffer.ByteBuf;
import net.createmod.catnip.math.VecHelper;
import net.createmod.catnip.platform.CatnipServices;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.NonnullDefault;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static com.rae.creatingspace.init.ingameobject.SoundInit.ROCKET_LAUNCH;

@NonnullDefault
public class RocketContraptionEntity extends AbstractContraptionEntity implements MenuProvider {
    //TODO space beacon

    public static final      EntityDataAccessor<RocketStatus>         STATUS_DATA_ACCESSOR =
            SynchedEntityData.defineId(RocketContraptionEntity.class, EntityDataSerializersInit.STATUS_SERIALIZER);
    //TODO prevent the rocket from consuming fuel when world is loading ? correct gestion of client player loading
    // to avoid player falling out of the rocket ( do we force the player to be transported to where the rocket is
    // (it may move while the player is away)
    private static final     Logger                                   LOGGER               = LogUtils.getLogger();
    static                   int                                      ROCKET_SOUND_LENGTH  = 35;
    private static @Nullable Codec<HashMap<TagKey<Fluid>, Float>>     CODEC_MAP_CONSUMPTION;
    public                   float                                    totalThrust          = 0;
    public                   float                                    initialMass;//TODO replace by inventory manager
    public @Nullable         FlightDataHelper.RocketAssemblyData      assemblyData;
    //end of inventory management
    //TODO make a record and CODEC
    //TODO this should go to the inventory manager
    public                   HashMap<TagKey<Fluid>, ArrayList<Fluid>> consumableFluids     = new HashMap<>();
    public                   RocketScheduleRuntime                    schedule;
    public @Nullable                  RocketPath                      nextPath;
    int                                                       soundEffectTickCount       = 0;
    double                                                    clientOffsetDiff;

    //TODO don't use that anymore
    double                                                    speed;

    //TODO replace by calls to the inventory manager
    HashMap<TagKey<Fluid>, RocketContraption.ConsumptionInfo> realPerTagFluidConsumption;// to separate the fluids -> ratio of the engine ?
    HashMap<TagKey<Fluid>, Float>                             partialDrainAmountPerFluid = new HashMap<>();
    //TODO remove this. The Flight recoders are not meant to be used this way anymore,
    // the flight recorder will just capture the rocket status when they are actors. Also change the name and textures
    // they are misleading.
    private List<BlockPos> localPosOfFlightRecorders;


    //initializing and saving methods
    //make the launch after the assembling of the rocket.
    public RocketContraptionEntity(EntityType<?> type, Level level) {
        super(type, level);
        schedule = new RocketScheduleRuntime(this);
    }


    //initializing and saving methods

    public static RocketContraptionEntity create(Level level, RocketContraption contraption) {
        RocketContraptionEntity entity =
                new RocketContraptionEntity(EntityInit.ROCKET_CONTRAPTION.get(), level);
        entity.setContraption(contraption);
        entity.realPerTagFluidConsumption = new HashMap<>();
        entity.consumableFluids = new HashMap<>();
        entity.totalThrust = contraption.getThrust();
        entity.localPosOfFlightRecorders = contraption.getLocalPosOfFlightRecorders();
        entity.noPhysics = false;
        LOGGER.info("finishing setting up parameters");
        return entity;
    }

    public double getAxisCoord() {
        Vec3 anchorVec = getAnchorVec();
        return anchorVec.y;
    }

    //the rocket kill itself upon arrival in other dim
    public float deltaV() {
        //wrong because no consideration for the ratio of propellants
        float         totalThrust     = 0;
        float         inertFluidsMass = 0;
        IFluidHandler fluidHandler    = contraption.getStorage().getFluids();
        int           nbrOfTank       = fluidHandler.getTanks();
        //both research of every consumable fluid and addition of the total consumption
        float totalTheoreticalConsumption = 0;
        //TODO that could be in the inventory manager of the rocket -> 1.8
        for (TagKey<Fluid> fluidTagKey : ((RocketContraption) this.contraption).getTPTFluidConsumption().keySet()) {
            //PropellantType combination = PropellantTypeInit.getSyncedPropellantRegistry().get(location);
            RocketContraption.ConsumptionInfo info = ((RocketContraption) this.contraption).getTPTFluidConsumption().get(fluidTagKey);
            //mean speed of ejected gasses for the fluid -> need to be done for a couple of tag -> ox/fuel
            totalTheoreticalConsumption += info.fluidConsumption();

            totalThrust += info.partialThrust();
            //initialise if not present
            searchForFluid(this, fluidTagKey);

        }

        float meanVe = totalThrust > 0 ? totalThrust / totalTheoreticalConsumption : 0;
        // massForEachPropellant is just to determine if there is enough fluid,
        // need to be called after the consumedFluids map is build
        HashMap<TagKey<Fluid>, Integer> massForEachPropellant =
                getMassMap(this);


        for (int i = 0; i < nbrOfTank; i++) {
            FluidStack fluidInTank = fluidHandler.getFluidInTank(i);
            FluidType  fluidType   = fluidInTank.getFluid().getFluidType();

            inertFluidsMass += (float) (fluidInTank.getAmount() * fluidType.getDensity()) / 1000;
        }
        float initialPropellantMass = 0;
        for (int mass : massForEachPropellant.values()) {
            initialPropellantMass += mass;
        }
        float emptyMass = inertFluidsMass + ((RocketContraption) contraption).getDryMass();
        return (float) (meanVe * Math.log((emptyMass + initialPropellantMass) / (emptyMass)));
    }

    public static void searchForFluid(RocketContraptionEntity rocketContraptionEntity, TagKey<Fluid> tag) {
        rocketContraptionEntity.consumableFluids.put(tag, new ArrayList<>());
        IFluidHandler fluidHandler = rocketContraptionEntity.contraption.getStorage().getFluids();
        int           nbrOfTank    = fluidHandler.getTanks();

        for (int i = 0; i < nbrOfTank; i++) {
            FluidStack fluidInTank = fluidHandler.getFluidInTank(i);
            if (fluidInTank.getFluid().is(tag)) {
                if (!rocketContraptionEntity.consumableFluids.get(tag).contains(fluidInTank.getFluid())) {
                    rocketContraptionEntity.consumableFluids.get(tag).add(fluidInTank.getFluid());
                }
            }
        }
    }

    public static HashMap<TagKey<Fluid>, Integer> getMassMap(RocketContraptionEntity rocketContraptionEntity) {

        HashMap<TagKey<Fluid>, Integer> massForEachPropellant = new HashMap<>();
        //remove the string from the consumableFluids
        ArrayList<TagKey<Fluid>> allPropellantTags = new ArrayList<>(rocketContraptionEntity.consumableFluids.keySet());
        IFluidHandler            fluidHandler      = rocketContraptionEntity.contraption.getStorage().getFluids();
        int                      nbrOfTank         = fluidHandler.getTanks();

        for (TagKey<Fluid> consumedFluid : allPropellantTags) {
            for (int i = 0; i < nbrOfTank; i++) {
                FluidStack fluidInTank = fluidHandler.getFluidInTank(i);
                FluidType  fluidType   = fluidInTank.getFluid().getFluidType();
                if (fluidInTank.getFluid().is(consumedFluid)) {
                    Integer prevFluidMass = massForEachPropellant.get(consumedFluid);
                    if (prevFluidMass == null) {
                        prevFluidMass = 0;
                    }
                    float ro = (float) fluidType.getDensity() / 1000;
                    massForEachPropellant.put(consumedFluid, (int) (prevFluidMass +
                            fluidHandler.getFluidInTank(i).getAmount() * ro));

                }
            }
        }
        return massForEachPropellant;
    }

    @Override
    public void tick() {
        //movement is bugged when in ground -> avoid collision by slowing down upon landing ? or breaking blocks
        boolean wasRunning = isInPropulsionPhase();
        if (isInPropulsionPhase()) {
            if (soundEffectTickCount <= 0) {
                //level.playSeededSound(null, this, SoundEvents.ALLAY_HURT, SoundSource.MASTER, 1, 1,0);
                if (!level().isClientSide) playSound(ROCKET_LAUNCH.get(), 1, 1);
                soundEffectTickCount = ROCKET_SOUND_LENGTH;
            } else {
                soundEffectTickCount--;
            }
        }
        schedule.tick(level());
        super.tick();
        if (wasRunning && !isInPropulsionPhase()) {
            schedule.destinationReached();
        }
    }

    @Override
    protected void tickContraption() {
        if (!(contraption instanceof RocketContraption))
            return;

        if (level().isClientSide) {
            clientOffsetDiff *= .75f;
            updateClientMotion();
        }

        tickActors();
        if (!level().isClientSide) {
            if (isInPropulsionPhase()) {
                tickConsumptionAndSpeed();
                tickDimensionChangeLogic();

                double travelDirY = Math.signum(getDeltaMovement().y);
                boolean collided = manageCollision(this);

                if (tickCount > 2 || collided) {
                    Vec3 moveVec = VecHelper.clampComponentWise(getDeltaMovement(), (float) 1);
                    move(moveVec.x, moveVec.y, moveVec.z);
                }

                if (collided) {
                    getEntityData().set(STATUS_DATA_ACCESSOR, isReentry() ? RocketStatus.IDLE : RocketStatus.COLLISION);
                    setContraptionMotion(Vec3.ZERO);
                    this.speed = 0;
                    //Snap y to a full block, back out of whatever we hit: up when landing, down when blocked while rising.
                    //No snap without a travel direction: flooring then could sink the rocket.
                    if (travelDirY != 0) {
                        double snappedY = travelDirY < 0 ? Math.ceil(getY() - SNAP_TOLERANCE)
                                : Math.floor(getY() + SNAP_TOLERANCE);
                        setPos(getX(), snappedY, getZ());
                    }
                }

            } else {
                setContraptionMotion(Vec3.ZERO);
                this.speed = 0;
            }
            sendPacket();
        }
    }

    private static final double COLLISION_EPSILON = 1.0E-4;
    private static final double SNAP_TOLERANCE = 1.0E-3;

    //TODO in the future put that in a Util class
    private static boolean manageCollision(AbstractContraptionEntity rocket) {
        Vec3 originalMotion = rocket.getDeltaMovement();
        double startY = rocket.position().y;
        double dir = Math.signum(originalMotion.y);

        Vec3 candidate = originalMotion;
        Double boundary = null; // lazily computed on first collision
        boolean collided = false;

        while (true) {
            rocket.setContraptionMotion(candidate);
            ((RocketContraptionEntity)rocket).speed = candidate.length();

            boolean collides = ContraptionCollider.collideBlocks(rocket)
                    || rocket.level().getMaxBuildHeight() < rocket.getBoundingBox().maxY + candidate.y;

            if (!collides)
                break;

            collided = true;

            if (dir == 0) {
                candidate = Vec3.ZERO;
                rocket.setContraptionMotion(candidate);
                ((RocketContraptionEntity)rocket).speed = candidate.length();
                break;
            }

            if (boundary == null) {
                double targetY = startY + originalMotion.y;
                boundary = dir > 0 ? Math.floor(targetY) : Math.ceil(targetY);
            } else {
                boundary -= dir;
            }

            // pull back a hair from the exact boundary so float error can't push us back into collision
            double safeY = boundary - dir * COLLISION_EPSILON;

            // if that safe target isn't actually a forward step from our current position, no room left
            boolean noRoom = dir > 0 ? safeY < startY + COLLISION_EPSILON
                    : safeY > startY - COLLISION_EPSILON;
            if (noRoom) {
                candidate = Vec3.ZERO;
                rocket.setContraptionMotion(candidate);
                ((RocketContraptionEntity)rocket).speed = candidate.length();
                break;
            }

            candidate = new Vec3(originalMotion.x, safeY - startY, originalMotion.z);
        }
        return collided;
    }

    @Override
    public Vec3 applyRotation(Vec3 localPos, float partialTicks) {
        return localPos;
    }

    @Override
    public Vec3 reverseRotation(Vec3 localPos, float partialTicks) {
        return localPos;
    }

    @Override
    protected void defineSynchedData(SynchedEntityData.Builder builder) {
        super.defineSynchedData(builder.define(STATUS_DATA_ACCESSOR, RocketStatus.IDLE));
    }

    @Override
    protected void writeAdditional(CompoundTag compound, HolderLookup.Provider registries, boolean spawnPacket) {

        //compound.put("initialPosMap", RocketControlsBlockEntity.putPosMap(this.initialPosMap));
        compound.putLongArray("localPosOfFlightRecorders", CSNBTUtil.BlockPosToLong(this.localPosOfFlightRecorders));//to remove
        compound.putFloat("initialMass", this.initialMass);
        compound.put("realPerTagFluidConsumption", RocketContraption.TPTF_CODEC.encodeStart(NbtOps.INSTANCE, this.realPerTagFluidConsumption).resultOrPartial().orElseGet(CompoundTag::new));
        compound.put("partialDrainAmountPerFluid", getCodecMapConsumption().encodeStart(NbtOps.INSTANCE, this.partialDrainAmountPerFluid).resultOrPartial().orElseGet(CompoundTag::new));

        compound.put("assemblyData", FlightDataHelper.RocketAssemblyData.toNBT(this.assemblyData));
        compound.putFloat("thrust", this.totalThrust);
        compound.putString("status", this.entityData.get(STATUS_DATA_ACCESSOR).toString());
        compound.put("nextPath", nextPath != null ? nextPath.serialize() : new CompoundTag());
        compound.put("Runtime", schedule.write(registries));

        super.writeAdditional(compound, registries, spawnPacket);
    }

    //saving and getters
    @Override
    protected void readAdditional(CompoundTag compound, boolean spawnData) {
        super.readAdditional(compound, spawnData);
        this.localPosOfFlightRecorders = CSNBTUtil.LongsToBlockPos(compound.getLongArray("localPosOfFlightRecorders"));//to remove
        this.totalThrust = compound.getFloat("thrust");
        this.initialMass = compound.getFloat("initialMass");
        this.realPerTagFluidConsumption = new HashMap<>(RocketContraption.TPTF_CODEC.parse(NbtOps.INSTANCE, compound.getCompound("realPerTagFluidConsumption")).result().orElse(new HashMap<>()));
        this.partialDrainAmountPerFluid = getCodecMapConsumption().parse(NbtOps.INSTANCE, compound.getCompound("partialDrainAmountPerFluid")).result().orElse(new HashMap<>());
        this.assemblyData = FlightDataHelper.RocketAssemblyData.fromNBT(compound.getCompound("assemblyData"));
        this.entityData.set(STATUS_DATA_ACCESSOR, RocketStatus.valueOf(compound.getString("status")));

        this.nextPath = RocketPath.parse((CompoundTag) compound.get("nextPath"));
        this.schedule.read(level().registryAccess(), (CompoundTag) compound.get("Runtime"));

        for (TagKey<Fluid> fluid : realPerTagFluidConsumption.keySet()) {
            RocketContraptionEntity.searchForFluid(this, fluid);
        }
    }

    // used to know if the rocket is going up or down
    @Override
    public void disassemble() {
        //doesn't work with create_interactive
        for (BlockPos localPos : this.localPosOfFlightRecorders) {
            StructureTemplate.StructureBlockInfo oldStructureInfo = this.contraption.getBlocks().get(localPos);
            CompoundTag                          nbt              = oldStructureInfo.nbt();
            assert nbt != null;
            nbt.put("lastAssemblyData", FlightDataHelper.RocketAssemblyData.toNBT(this.assemblyData));
            StructureTemplate.StructureBlockInfo newStructureInfo =
                    new StructureTemplate.StructureBlockInfo(oldStructureInfo.pos(), oldStructureInfo.state(), nbt);
            this.contraption.getBlocks().put(localPos, newStructureInfo);
        }
        super.disassemble();
    }

    @Override
    protected StructureTransform makeStructureTransform() {
        return new StructureTransform(BlockPos.containing(getAnchorVec().add(.5, .5, .5)), 0, 0, 0);
    }

    @Override
    protected float getStalledAngle() {
        return 0;
    }

    @Override
    protected void handleStallInformation(double x, double y, double z, float angle) {
        setPosRaw(x, y, z);
        clientOffsetDiff = 0;
    }
    //merge that with the static method ?

    @Override
    public ContraptionRotationState getRotationState() {
        return ContraptionRotationState.NONE;
    }

    @Override
    public Vec3 getContactPointMotion(Vec3 globalContactPoint) {
        if (contraption instanceof TranslatingContraption)
            return getDeltaMovement();
        return super.getContactPointMotion(globalContactPoint);
    }

    @OnlyIn(Dist.CLIENT)
    @Override
    public void applyLocalTransforms(PoseStack matrixStack, float partialTicks) {
    }

    public static Codec<HashMap<TagKey<Fluid>, Float>> getCodecMapConsumption() {
        if (CODEC_MAP_CONSUMPTION == null) {
            CODEC_MAP_CONSUMPTION = Codec.unboundedMap(TagKey.codec(Registries.FLUID), Codec.FLOAT)
                    .xmap(HashMap::new, i -> i);
        }
        return CODEC_MAP_CONSUMPTION;
    }

    //only works if the rocket is moving straight up or down
    public void updateClientMotion() {
        Vec3 motion = new Vec3(0, (speed + clientOffsetDiff / 2f) * ServerSpeedProvider.get(), 0);

        motion = VecHelper.clampComponentWise(motion, 1);
        //setContraptionMotion(motion);
        move(motion.x, motion.y, motion.z);
    }

    protected void tickConsumptionAndSpeed() {
        if (level().isClientSide())
            return;

        float gravity = CSDimensionUtil.gravity(this.level().dimension().location());

        if (!isReentry()) {
            if (!level().isClientSide())
                consumePropellant(this);
        }

        Vec3 movementVec;
        float acceleration = getAcceleration(initialMass, (int) totalThrust, gravity, isReentry());

        float speed = getPerTickSpeed(acceleration);
        movementVec = new Vec3(0, speed, 0);

        this.speed = speed;
        setContraptionMotion(movementVec);
    }

    private void tickDimensionChangeLogic() {
        if (position().get(Direction.Axis.Y) > 300 && !isReentry()) {


            assert this.nextPath != null;
            ServerLevel destServerLevel = Objects.requireNonNull(this.level().getServer()).getLevel(
                    ResourceKey.create(Registries.DIMENSION, this.nextPath.destination)
            );

            if (destServerLevel != null) {

                this.changeDimension(CustomTeleporter.getTransition(this, destServerLevel));
            } else {
                LOGGER.error("rocket failed to get server for destination : {}", this.nextPath.destination);
                this.entityData.set(STATUS_DATA_ACCESSOR, RocketStatus.ON_FINAL);
            }
        }
    }

    public boolean isReentry() {
        return this.entityData.get(STATUS_DATA_ACCESSOR) == RocketStatus.ON_FINAL;
    }

    public void sendPacket() {
        CatnipServices.NETWORK.sendToClientsTrackingEntity(this,
                new RocketContraptionUpdatePacket(getId(), getAxisCoord(), this.speed));
    }

    @OnlyIn(Dist.CLIENT)
    public static void handlePacket(RocketContraptionUpdatePacket packet) {
        assert Minecraft.getInstance().level != null;
        Entity entity = Minecraft.getInstance().level.getEntity(packet.entityID);
        if (!(entity instanceof RocketContraptionEntity ce))
            return;
        ce.speed = packet.speed;
        ce.clientOffsetDiff = packet.coord - ce.getAxisCoord();
    }

    private void consumePropellant(RocketContraptionEntity rocketContraptionEntity) {
        if (level().isClientSide()) {
            return;
        }
        RocketContraption rocketContraption = (RocketContraption) rocketContraptionEntity.contraption;
        IFluidHandler     fluidHandler      = rocketContraption.getStorage().getFluids();
        //need to construct a map of drainAmount and partial drain -> map of couple/record(int,float)
        //make in a loop so it look for every one ?
        for (TagKey<Fluid> fluidTag : realPerTagFluidConsumption.keySet()) {
            RocketContraption.ConsumptionInfo info                  = realPerTagFluidConsumption.get(fluidTag);
            Float                             prevPartialDrainValue = partialDrainAmountPerFluid.get(fluidTag);
            ArrayList<Fluid>                  fluids                = consumableFluids.get(fluidTag);
            if (!(fluids == null || fluids.isEmpty())) {

                Fluid oxFluid = fluids.get(0);

                FluidType oxFluidType = oxFluid.getFluidType();
                float     rho         = (float) oxFluidType.getDensity() / 1000;

                float amount = info.fluidConsumption() / rho; // oxConsumption in kg, rho in kg/mb
                if (prevPartialDrainValue == null) {
                    prevPartialDrainValue = 0f;
                }
                float partialConsumedAmount = prevPartialDrainValue;
                partialConsumedAmount = partialConsumedAmount + amount - ((int) amount);

                if (partialConsumedAmount >= 1) {
                    amount = amount + 1;
                    partialConsumedAmount = partialConsumedAmount - 1;
                }
                partialDrainAmountPerFluid.put(fluidTag, partialConsumedAmount);


                int consumedOx = fluidHandler.drain(new FluidStack(oxFluid, (int) amount), IFluidHandler.FluidAction.EXECUTE).getAmount();//drain ox

                if (consumedOx == 0) {
                    RocketContraptionEntity.searchForFluid(this, fluidTag);
                }
            }
        }
    }

    public static float getAcceleration(float initialMass, int thrust, float gravity, boolean reentry) {
        if (!reentry) {
            float acceleration = (float) thrust / initialMass;
            return (acceleration - gravity);
        } else {
            return -gravity;
        }
    }

    private static float getPerTickSpeed(float acceleration) {
        float perTickSpeed;
        perTickSpeed = (float) (Math.signum(acceleration) * Math.log(1.4 + Math.abs(acceleration) / 20));
        perTickSpeed = Mth.clamp(perTickSpeed, -1, 1);
        return perTickSpeed;
    }

    private void stopRocket() {
        getEntityData().set(STATUS_DATA_ACCESSOR, RocketStatus.IDLE);
        setContraptionMotion(Vec3.ZERO);
    }

    public boolean isInPropulsionPhase() {
        return this.entityData.get(STATUS_DATA_ACCESSOR).propelled_phase;
    }

    @Override
    public boolean isSilent() {
        return false;
    }

    @Override
    public boolean causeFallDamage(float p_146828_, float p_146829_, DamageSource damageSource) {
        return false;
    }

    /**
     * necessary to avoid "vibration" the  updateClientMotion() is used to sync client to server entity
     */
    @Override
    @OnlyIn(Dist.CLIENT)
    public void lerpTo(double x, double y, double z, float yRot, float xRot, int steps) {
    }

    //TODO remake this based on the carriage logic (passenger logic only)
    @Override
    public @Nullable Entity changeDimension(DimensionTransition transition) {
        if (!CommonHooks.onTravelToDimension(this, transition.newLevel().dimension())) {
            return null;
        } else {
            if (this.level() instanceof ServerLevel serverlevel && !this.isRemoved()) {
                    ServerLevel  destinationLevel  = transition.newLevel();
                    List<Entity> passengers        = this.getPassengers();
                    List<Entity> collidingEntities = level().getEntities(this, this.getBoundingBox());
                    collidingEntities.removeAll(passengers);
                    this.unRide();
                    //List<Entity> transportedPassengers = new ArrayList<>();
                    //List<Entity> transportedCE         = new ArrayList<>();

                    //doesn't that means that we make the passengers move first ? we should restore the offsets to the rocket afterward to avoid issues
                    /*for (Entity entity : passengers) {
                        Entity entity1 = entity.changeDimension(transition);
                        if (entity1 != null) {
                            transportedPassengers.add(entity1);
                        }
                    }
                    for (Entity entity : collidingEntities) {
                        Entity entity1 = entity.changeDimension(transition);
                        if (entity1 != null) {
                            transportedCE.add(entity1);
                        }
                    }*/
                    BlockPos previousRocketPos = this.getOnPos();
                    serverlevel.getProfiler().push("changeDimension");
                    RocketContraptionEntity newEntity = destinationLevel.dimension() == serverlevel.dimension() ? this : (RocketContraptionEntity) this.getType().create(destinationLevel);
                    if (newEntity != null) {
                        if (this != newEntity) {
                            newEntity.restoreFrom(this);
                            this.removeAfterChangingDimensions();
                        }

                        newEntity.moveTo(transition.pos().x, transition.pos().y, transition.pos().z, transition.yRot(), newEntity.getXRot());
                        newEntity.setDeltaMovement(transition.speed());
                        if (this != newEntity) {
                            destinationLevel.addDuringTeleport(newEntity);
                        }
                        //adding previously riding passengers and collidingEntities ( separated, so they keep riding when arriving)
                        for (int i = 0; i < passengers.size(); i++) {
                            Entity passenger = passengers.get(i);
                            passenger.moveTo(transition.pos().x, transition.pos().y, transition.pos().z, passenger.getYRot(), passenger.getXRot());

                            if (passenger instanceof ServerPlayer player) {
                                player.changeDimension(transition);
                                newEntity.addSittingPassenger(player, i);
                            } else {
                                if (!(passenger instanceof Player)) {
                                    passenger.changeDimension(transition);
                                    newEntity.addSittingPassenger(passenger, i);
                                }
                            }
                        }
                        for (Entity movedEntity : collidingEntities) {
                            BlockPos posDif = movedEntity.getOnPos().subtract(previousRocketPos);
                            movedEntity.moveTo(transition.pos().x + posDif.getX(), transition.pos().y + posDif.getY(), transition.pos().z + posDif.getZ(), movedEntity.getYRot(), movedEntity.getXRot());

                            if (movedEntity instanceof ServerPlayer player) {
                                player.changeDimension(transition);
                            } else {
                                if (!(movedEntity instanceof Player)) {
                                    movedEntity.changeDimension(transition);
                                }
                            }
                        }

                        if (CSDimensionUtil.isOrbit(destinationLevel.dimension().location())) {
                            //entity.disassemble();
                            newEntity.stopRocket();
                            newEntity.schedule.destinationReached();
                        } else {
                            newEntity.entityData.set(STATUS_DATA_ACCESSOR, RocketStatus.ON_FINAL);
                        }
                        serverlevel.resetEmptyTime();
                        destinationLevel.resetEmptyTime();
                    }
                    transition.postDimensionTransition().onTransition(newEntity);
                    serverlevel.getProfiler().pop();
                    return newEntity;
            }

            return null;
        }
    }

    @Override
    public AABB getBoundingBoxForCulling() {
        return isInPropulsionPhase() ?
                new AABB(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                        Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE) :
                super.getBoundingBoxForCulling();
    }

    public int countPlayerPassengers() {
        AtomicInteger count = new AtomicInteger();
        getIndirectPassengers()
                .forEach(p -> {
                    if (p instanceof Player)
                        count.incrementAndGet();
                });
        return count.intValue();
    }

    @Override
    public SoundSource getSoundSource() {
        return SoundSource.MASTER;
    }

    //navigation part (schedule)
    public void successfulNavigation() {
    }

    public int startNavigation(RocketPath nextPath) {
        if (!level().isClientSide()) {
            //so the pos is initialized
            this.nextPath = nextPath;
            //this.destination = nextPath.destination;
            getEntityData().set(STATUS_DATA_ACCESSOR, RocketStatus.TRAVELING);

            //shouldHandleCalculation = false;
            handelTrajectoryCalculation(this);
            if (getEntityData().get(STATUS_DATA_ACCESSOR).equals(RocketStatus.COLLISION)) {
                return -1;
            }
        }
        //fail according to handleTrajectoryCalculation ?
        return 0;
    }

    /**
     * should only be used on the server
     */
    public static void handelTrajectoryCalculation(RocketContraptionEntity rocketContraptionEntity) {
        //System.out.println(rocketContraptionEntity.deltaV());

        RocketContraption contraption = (RocketContraption) rocketContraptionEntity.contraption;

        assert rocketContraptionEntity.nextPath != null;
        float deltaVNeeded = (float) rocketContraptionEntity.nextPath.cost;
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("-------------------trajectory calculation---------------------");
        }
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("initial delta V prevision{}", contraption.getStorage().getCurrentDeltaV());

        }

        if (contraption == null) {
            CreatingSpace.LOGGER.warn("no contraption, aborting calculation");
            return;
        }

        //both research of every consumable fluid and addition of the total consumption

        //TODO that could be in the inventory manager of the rocket -> 1.8
        //hmmmm, maybe do that elsewhere ?
        float totalThrust = rocketContraptionEntity.totalThrust;
        for (TagKey<Fluid> fluid : ((RocketContraption) rocketContraptionEntity.contraption).getTPTFluidConsumption().keySet()) {
            searchForFluid(rocketContraptionEntity, fluid);
        }


        float meanVe                      = ((RocketContraption) rocketContraptionEntity.contraption).getStorage().getMeanVe();
        float totalTheoreticalConsumption = totalThrust / meanVe;
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("finished propellants loading pass, result :");
            CreatingSpace.LOGGER.info("thrust : {}N", totalThrust);
            CreatingSpace.LOGGER.info("total theoretical consumption : {} Kg/s", totalTheoreticalConsumption);
            CreatingSpace.LOGGER.info("mean exhaust velocity {} m/s", meanVe);
            CreatingSpace.LOGGER.info("consumable fluid found in rocket : {}", rocketContraptionEntity.consumableFluids);
        }

        // massForEachPropellant is just to determine if there is enough fluid,
        // need to be called after the consumedFluids map is build
        HashMap<TagKey<Fluid>, Integer> massForEachPropellant = getMassMap(rocketContraptionEntity);
        float                           initialPropellantMass = contraption.getStorage().getPropellantMass();

        float emptyMass = contraption.getStorage().getInertFluidMass() + contraption.getDryMass();
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("finished mass pass, result:");
            CreatingSpace.LOGGER.info("total initial mass for propellants {}Kg", initialPropellantMass);
            CreatingSpace.LOGGER.info("inert mass {} Kg (inert fluid {}| dry mass{})", emptyMass, contraption.getStorage().getInertFluidMass(), contraption.getDryMass());
        }

        float finalPropellantMass = (float) ((emptyMass + initialPropellantMass) / Math.exp(deltaVNeeded / meanVe) - emptyMass);

        float consumedPropellantMass = initialPropellantMass - finalPropellantMass;
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("estimated propellant consumption : {} Kg", consumedPropellantMass);
        }

        rocketContraptionEntity.initialMass = emptyMass + initialPropellantMass;

        int distance = (int) (300 - rocketContraptionEntity.position().y());

        float gravity = CSDimensionUtil.gravity(rocketContraptionEntity.level().dimension().location());

        float acceleration = totalThrust / (emptyMass + initialPropellantMass) - gravity;
        float perTickSpeed = getPerTickSpeed(acceleration);

        float totalTickTime = distance / perTickSpeed;
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("distance : {}", distance);
            CreatingSpace.LOGGER.info("speed : {}blocks/ticks", perTickSpeed);
            CreatingSpace.LOGGER.info("travel time : {} ticks", totalTickTime);
        }
        //fill the real consumption map and fill the consumedMass map for mass verification
        HashMap<TagKey<Fluid>, Float> consumedMassForEachPropellant = new HashMap<>();//just to determine if there is enough fluid
        float                         realPartialConsumption        = consumedPropellantMass / totalTheoreticalConsumption;
        for (TagKey<Fluid> fluidTagKey : ((RocketContraption) rocketContraptionEntity.contraption).getTPTFluidConsumption().keySet()) {
            RocketContraption.ConsumptionInfo info = ((RocketContraption) rocketContraptionEntity.contraption).getTPTFluidConsumption().get(fluidTagKey);
            //that's the consumed mass for the ensemble of engine with the same propellant combination
            Float correctedConsumptions = info.fluidConsumption() * realPartialConsumption / totalTickTime;

            rocketContraptionEntity.realPerTagFluidConsumption.put(fluidTagKey, new RocketContraption.ConsumptionInfo(correctedConsumptions, info.partialThrust()));
            consumedMassForEachPropellant.put(fluidTagKey,
                    consumedMassForEachPropellant.getOrDefault(fluidTagKey, 0f) + correctedConsumptions);
        }

        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("finished correction of consumption path :");
            CreatingSpace.LOGGER.info("consumed mass for each fluid tag : {}", consumedMassForEachPropellant);
            CreatingSpace.LOGGER.info("consumed mass per propellant : {}", rocketContraptionEntity.realPerTagFluidConsumption);
        }
        //verify if there is enough fluid
        FlightDataHelper.RocketAssemblyData assemblyData =
                FlightDataHelper.RocketAssemblyData.create(
                        massForEachPropellant,
                        consumedMassForEachPropellant,
                        finalPropellantMass,
                        totalThrust,
                        (emptyMass + initialPropellantMass) * gravity);
        rocketContraptionEntity.assemblyData = assemblyData;
        if (CSConfigs.COMMON.additionalLogInfo.get()) {
            CreatingSpace.LOGGER.info("determining if the rocket can go :");
            CreatingSpace.LOGGER.info(String.valueOf(assemblyData));
        }
        if (distance <= 0) {
            rocketContraptionEntity.getEntityData().set(STATUS_DATA_ACCESSOR, RocketStatus.PROPULSION_ISSUE);
            return;
        }
        if (assemblyData.hasFailed()) {
            rocketContraptionEntity.getEntityData().set(STATUS_DATA_ACCESSOR, RocketStatus.FUEL_ISSUE);
            return;
        }
        rocketContraptionEntity.getEntityData().set(STATUS_DATA_ACCESSOR, RocketStatus.TRAVELING);
    }

    @Override
    public @Nullable AbstractContainerMenu createMenu(int i, Inventory inventory, Player player) {
        return RocketMenu.create(i, inventory, this);
    }

    public enum RocketStatus implements StringRepresentable {

        //replacement for the RUNNING_ENTITY_DATA_ACCESSOR and REENTRY_ENTITY_DATA_ACCESSOR
        IDLE(false),
        TRAVELING(true),//going up to the next dimension
        PROPULSION_ISSUE(false),//going up to the next dimension
        COLLISION(false),//used when physically blocked
        FUEL_ISSUE(false),
        ON_FINAL(true);
        public static final Codec<RocketStatus>                CODEC        = StringRepresentable.fromEnum(RocketStatus::values);
        public static final StreamCodec<ByteBuf, RocketStatus> STREAM_CODEC = ByteBufCodecs.fromCodec(CODEC);
        final               boolean                            propelled_phase;

        RocketStatus(boolean propelled_phase) {
            this.propelled_phase = propelled_phase;
        }

        @Override
        public String getSerializedName() {
            return this.name().toLowerCase();
        }
    }
}
