package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 服务端 → 客户端：目标维度（远端视区）里出现了一个实体，请把它作为<b>远端镜像</b>建出来。
 *
 * <h2>为什么不用原版 {@code ClientboundAddEntityPacket}</h2>
 * <p>原版那条包的设计前提是「服务端追踪到的实体一定和玩家在<b>同一个</b> {@code ServerLevel}」。
 * 它的接收端 {@code ClientPacketListener#handleAddEntity} 会把实体直接交给
 * {@code ClientLevel.addEntity}，而客户端全程<b>只有一个 {@code ClientLevel}</b>——也就是玩家
 * 真正站着的那一个维度。于是同一条包在两种场景里都是错的：
 * <ul>
 *   <li><b>跨维度</b>：目标维度的实体被塞进玩家所在的维度，坐标按本维度解释。玩家会在自己世界里
 *       看到一个凭空出现的僵尸/掉落物，而门里该看到的那只反而没有——完全无效。</li>
 *   <li><b>同维度但远距</b>：原版追踪被 {@code ChunkMap#isChunkTracked} 与
 *       {@code applyChunkTrackingView} 的 {@code player.level() == this.level} 守卫挡住，跨维度时
 *       一个包都不会发；即便同维度，被追踪的也是"玩家周围"而不是"门对侧那片视区"，
 *       原版会把实体塞到玩家世界里成为幽灵实体（能被拾取、能撞人、能被 F3 看见）。</li>
 * </ul>
 * <p>所以远端实体<b>必须自带维度键</b>：客户端按 {@code dimension} 把镜像放进"某维度的远端视图"，
 * 而不是放进自己的世界。这正是本包比原版多一个 {@code dimension} 字段的原因。
 *
 * <h2>为什么镜像必须回填 {@code entityId}</h2>
 * <p>客户端 {@code new} 出来的实体在构造器里会从 {@code Entity.ENTITY_COUNTER} 领到一个<b>全新的</b>
 * id，与服务端那个毫无关系。后续的 {@link RemoteEntityUpdatePayload} /
 * {@link RemoteEntityRemovePayload} 全部按服务端 id 寻址，不回填 {@code setId(serverId)} 的话
 * 更新与移除会永远打空。服务端 id 是 JVM 内全局递增的，跨维度不会撞号，可以安全地当远端主键。
 *
 * <h2>为什么还要带 {@code name}</h2>
 * <p>玩家类实体的客户端镜像必须用 {@code new RemotePlayer(ClientLevel, GameProfile)} 构造，
 * 而 {@code GameProfile} 的 name 不允许为空：{@code Player(Level, BlockPos, float, GameProfile)}
 * 在构造器里做 {@code setUUID(profile.getId())}，profile 为 null 直接 NPE，profile 里的 name 为空
 * 则会在 {@code GameProfile} 构造处就失败。所以玩家名必须从服务端带过来，客户端拿不到任何别的来源。
 *
 * <p>名字<b>不在本包截断</b>：原版玩家名上限 16 字符，但服务端侧的名字要保真传递，
 * 截断职责放在客户端工厂里——那里才知道镜像最终要满足什么约束。
 *
 * <p>顺带说明两件<b>故意不做</b>的事：①不构造 {@code PlayerInfo}，所以远端镜像<b>不会</b>
 * 出现在 Tab 列表里，也不会影响本地玩家列表；②因此拿不到皮肤签名，镜像会退化成
 * {@code DefaultPlayerSkin}——这是已知限制，后续可用 textures 属性 + mixin 补齐。
 *
 * <h2>为什么这条包用 {@link RegistryFriendlyByteBuf}</h2>
 * <p>{@code ItemStack.OPTIONAL_STREAM_CODEC} 的类型是
 * {@code StreamCodec<RegistryFriendlyByteBuf, ItemStack>}——它按物品注册表 id 编码，必须有注册表访问权，
 * 裸 {@code ByteBuf} 上根本调不动（同 {@link CrossPortalSoundPayload}）。
 * 注册时用 {@code registrar.playToClient} 即可，与其它包的写法没有区别。
 *
 * <h2>为什么装备上限 8 且超出的直接丢</h2>
 * <p>原版 {@code Entity#getSlot} 里参与渲染的槽位一共 7 个（主手/副手/靴/腿/胸/头/身体盔甲），
 * 8 已经留了余量。客户端会按这个计数循环解码，若照抄一个被改大的计数，畸形包就能让解码器
 * 一次性分配巨大的列表——这是"被改包就能炸客户端"的输入。超出部分丢弃只影响装饰性装备，
 * 不影响实体存在性，属于最温和的降级。
 */
public record RemoteEntitySpawnPayload(String dimension, int entityId, UUID uuid, String name, String typeId,
                                       double x, double y, double z, float yRot, float xRot, float yHeadRot, float yBodyRot,
                                       int pose, byte flags, byte livingFlags, float health,
                                       List<ItemStack> equipment) implements CustomPacketPayload {

    /** 与客户端渲染槽位对齐的上限，见类注释最后一段。 */
    public static final int MAX_EQUIPMENT = 8;

    public static final Type<RemoteEntitySpawnPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "remote_entity_spawn"));

    public static final StreamCodec<RegistryFriendlyByteBuf, RemoteEntitySpawnPayload> STREAM_CODEC =
            StreamCodec.of(
                    (buf, payload) -> {
                        // 维度是远端镜像的路由键，必须第一个写：解码端要据此决定放进哪个远端视图。
                        ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                        ByteBufCodecs.VAR_INT.encode(buf, payload.entityId());
                        // UUID 用两个定长 long：16 字节恒定，比 varint 化的 UUID 编码更可预测，
                        // 也让这里不依赖任何版本相关的 UUID 编解码器。
                        buf.writeLong(payload.uuid().getMostSignificantBits());
                        buf.writeLong(payload.uuid().getLeastSignificantBits());
                        // 玩家名（非玩家实体为空串）：客户端要拿它构造 GameProfile，见类注释。
                        ByteBufCodecs.STRING_UTF8.encode(buf, payload.name());
                        // 实体类型走注册表名文本而不是数值 id：客户端据此从
                        // EntityType.byString 取类型，未知类型（对侧装了别的模组）可以整条跳过而不崩。
                        ByteBufCodecs.STRING_UTF8.encode(buf, payload.typeId());
                        buf.writeDouble(payload.x());
                        buf.writeDouble(payload.y());
                        buf.writeDouble(payload.z());
                        buf.writeFloat(payload.yRot());
                        buf.writeFloat(payload.xRot());
                        buf.writeFloat(payload.yHeadRot());
                        buf.writeFloat(payload.yBodyRot());
                        ByteBufCodecs.VAR_INT.encode(buf, payload.pose());
                        // 共享 flags（着火/潜行/疾跑/游泳/隐身/发光/鞘翅）与 LivingEntity flags 各一字节：
                        // 两者都是 8 位以内的位集，定长写死比 varint 更省也更好读。
                        buf.writeByte(payload.flags());
                        buf.writeByte(payload.livingFlags());
                        buf.writeFloat(payload.health());
                        int count = Math.min(payload.equipment().size(), MAX_EQUIPMENT);
                        ByteBufCodecs.VAR_INT.encode(buf, count);
                        for (int i = 0; i < count; i++) {
                            // OPTIONAL_* 会把空栈编成一个 0 长度标记，不必自己判空。
                            ItemStack.OPTIONAL_STREAM_CODEC.encode(buf, payload.equipment().get(i));
                        }
                    },
                    buf -> {
                        String dimension = ByteBufCodecs.STRING_UTF8.decode(buf);
                        int entityId = ByteBufCodecs.VAR_INT.decode(buf);
                        long most = buf.readLong();
                        long least = buf.readLong();
                        String name = ByteBufCodecs.STRING_UTF8.decode(buf);
                        String typeId = ByteBufCodecs.STRING_UTF8.decode(buf);
                        double x = buf.readDouble();
                        double y = buf.readDouble();
                        double z = buf.readDouble();
                        float yRot = buf.readFloat();
                        float xRot = buf.readFloat();
                        float yHeadRot = buf.readFloat();
                        float yBodyRot = buf.readFloat();
                        int pose = ByteBufCodecs.VAR_INT.decode(buf);
                        byte flags = buf.readByte();
                        byte livingFlags = buf.readByte();
                        float health = buf.readFloat();
                        // 双重夹取：负数（畸形 varint）夹到 0，否则 ArrayList 的预分配会直接抛异常；
                        // 超过上限的照 encode 侧同样丢弃，保证两端读到的条目数一致。
                        int count = Math.min(Math.max(ByteBufCodecs.VAR_INT.decode(buf), 0), MAX_EQUIPMENT);
                        List<ItemStack> equipment = new ArrayList<>(count);
                        for (int i = 0; i < count; i++) {
                            equipment.add(ItemStack.OPTIONAL_STREAM_CODEC.decode(buf));
                        }
                        return new RemoteEntitySpawnPayload(dimension, entityId, new UUID(most, least), name, typeId,
                                x, y, z, yRot, xRot, yHeadRot, yBodyRot, pose, flags, livingFlags, health, equipment);
                    });

    /**
     * 归一空引用，让"服务端本地构造的对象"和"解码出来的对象"语义完全一致。
     *
     * <p>{@code STRING_UTF8} 对 null 直接抛 NPE（dimension / name / typeId 三处都是），
     * {@code List} 为 null 则会在 {@code size()} 处炸；
     * 这些空引用都只该让这一条包失效，而不该把调用方的 bug 变成连接层的异常。UUID 同理归一成零 UUID
     * （客户端本来也会对缺失 uuid 的镜像跳过注册）。
     *
     * <p>装备列表做不可变拷贝并顺手替换 null 元素：{@code List.copyOf} 遇到 null 会抛 NPE，
     * 而这里最多只是某一格装备不显示。
     */
    public RemoteEntitySpawnPayload {
        dimension = dimension == null ? "" : dimension;
        name = name == null ? "" : name;
        typeId = typeId == null ? "" : typeId;
        uuid = uuid == null ? new UUID(0L, 0L) : uuid;
        if (equipment == null) {
            equipment = List.of();
        } else {
            List<ItemStack> sanitized = new ArrayList<>(equipment.size());
            for (ItemStack stack : equipment) {
                sanitized.add(stack == null ? ItemStack.EMPTY : stack);
            }
            equipment = List.copyOf(sanitized);
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
