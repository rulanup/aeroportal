package com.aeroportal.command;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalRemovalService;
import com.aeroportal.portal.PortalTargeting;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/**
 * 调试用命令：手工建门/列门/删门。
 *
 * <p>参数解析全部下沉成静态纯函数（{@link #parseCreateCrossDimension}、{@link #parseSetTarget}、
 * {@link #matchIdPrefix}、{@link #formatLinkLine}、{@link #formatListLine}）。这些函数只碰字符串与
 * {@link ResourceKey}，不依赖 {@link CommandSourceStack}，才能在纯 JUnit 里覆盖；
 * 命令本体只负责把解析结果接到世界和 {@link PortalLinkManager} 上。
 */
public final class AeroPortalsCommand {

    public static final double DEFAULT_WIDTH = 2.0;
    public static final double DEFAULT_HEIGHT = 3.0;

    /** 短码长度：8 位足够区分，又不必让人抄 36 个字符的完整 UUID。 */
    public static final int SHORT_ID_LENGTH = 8;

    /** 接受带连字符或不带连字符的十六进制前缀；长度上限就是 UUID 去掉连字符后的 32 位。 */
    private static final Pattern HEX_PREFIX = Pattern.compile("[0-9a-f]{1,32}");

    public record CreateArgs(BlockPos a, BlockPos b, Direction facing) {
    }

    /** 跨维度建门的解析结果；维度在解析阶段只做语法校验，是否存在要到运行时查注册表。 */
    public record CrossDimCreateArgs(BlockPos a, BlockPos b, Direction facing,
                                     ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
    }

    /**
     * settarget 的解析结果。
     *
     * <p>{@code coords} 为 null 表示只换目标维度、B 端点坐标保持不变——这是“同一扇门换个世界”
     * 的常见用法，不给坐标就不该搬门。
     */
    public record SetTargetArgs(ResourceKey<Level> dimB, BlockPos coords) {
    }

    public enum IdLookupStatus {
        MATCHED,
        NOT_FOUND,
        AMBIGUOUS,
        INVALID
    }

    /** {@code id} 只在 {@link IdLookupStatus#MATCHED} 时非空。 */
    public record IdLookup(IdLookupStatus status, UUID id) {
    }

    private record Corners(BlockPos a, BlockPos b) {
    }

    private AeroPortalsCommand() {
    }

    /** 纯解析，便于单测：六个整数 + 可选朝向（不含维度，保留给只建同维度门的旧调用方）。 */
    public static Optional<CreateArgs> parseCreate(String[] tokens) {
        Optional<Corners> corners = parseCorners(tokens);
        if (corners.isEmpty()) {
            return Optional.empty();
        }
        Direction facing = tokens.length >= 7 ? directionByName(tokens[6]).orElse(Direction.NORTH) : Direction.NORTH;
        return Optional.of(new CreateArgs(corners.get().a(), corners.get().b(), facing));
    }

    /**
     * 跨维度解析：{@code <x1 y1 z1 x2 y2 z2> [facing] [dimA] [dimB]}。
     *
     * <p>第 7 个参数只有在能解析成 {@link Direction} 时才当朝向，否则当 dimA——这样
     * {@code ... minecraft:overworld minecraft:the_nether} 与 {@code ... north minecraft:the_nether}
     * 两种写法都能用。省略的维度回落到 {@code executorDim}（执行者当前维度）。
     *
     * <p>{@code executorDim} 为 null 时直接失败：纯函数拿不到执行者维度，补不全默认值就宁可报错，
     * 不要静默把门建到主世界去。
     */
    public static Optional<CrossDimCreateArgs> parseCreateCrossDimension(String[] tokens, ResourceKey<Level> executorDim) {
        if (executorDim == null) {
            return Optional.empty();
        }
        Optional<Corners> corners = parseCorners(tokens);
        if (corners.isEmpty()) {
            return Optional.empty();
        }

        int index = 6;
        Direction facing = Direction.NORTH;
        if (index < tokens.length) {
            Optional<Direction> explicitFacing = directionByName(tokens[index]);
            if (explicitFacing.isPresent()) {
                facing = explicitFacing.get();
                index++;
            }
        }

        ResourceKey<Level> dimA = executorDim;
        ResourceKey<Level> dimB = executorDim;
        if (index < tokens.length) {
            Optional<ResourceKey<Level>> parsed = parseDimension(tokens[index]);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            dimA = parsed.get();
            index++;
        }
        if (index < tokens.length) {
            Optional<ResourceKey<Level>> parsed = parseDimension(tokens[index]);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            dimB = parsed.get();
            index++;
        }
        // 多余参数一律拒绝：打错字被静默忽略，比直接报错更难查
        if (index != tokens.length) {
            return Optional.empty();
        }
        return Optional.of(new CrossDimCreateArgs(corners.get().a(), corners.get().b(), facing, dimA, dimB));
    }

    /**
     * settarget 的参数解析：{@code <dimension> [x y z]}。
     *
     * <p>维度是必填的：省略维度时“只换维度”和“只挪坐标”都讲得通，纯函数分不清玩家的意图，
     * 宁可报错也不要猜一个默认维度把门挪到别处。坐标要么一个都不给（B 端点原地不动），
     * 要么必须给满三个——给一半说明打错了，静默补全会把门挪到玩家没想到的位置。
     */
    public static Optional<SetTargetArgs> parseSetTarget(String[] tokens) {
        if (tokens == null || tokens.length == 0) {
            return Optional.empty();
        }
        // 维度必须在解析阶段就过语法关：等到删完旧门才发现维度写错，代价太大
        Optional<ResourceKey<Level>> dimB = parseDimension(tokens[0]);
        if (dimB.isEmpty()) {
            return Optional.empty();
        }
        if (tokens.length == 1) {
            return Optional.of(new SetTargetArgs(dimB.get(), null));
        }
        if (tokens.length != 4) {
            return Optional.empty();
        }
        try {
            BlockPos pos = new BlockPos(Integer.parseInt(tokens[1]), Integer.parseInt(tokens[2]),
                    Integer.parseInt(tokens[3]));
            return Optional.of(new SetTargetArgs(dimB.get(), pos));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * 维度 id 的语法解析。只做字符串校验，不查注册表——纯函数里没有 server，
     * 维度是否真的存在由命令在运行时用 {@code MinecraftServer#getLevel} 兜底。
     */
    public static Optional<ResourceKey<Level>> parseDimension(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        try {
            // 非法字符/空路径/大写都会抛 ResourceLocationException（RuntimeException 的子类）
            ResourceLocation id = ResourceLocation.parse(raw);
            return Optional.of(ResourceKey.create(Registries.DIMENSION, id));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Optional<Corners> parseCorners(String[] tokens) {
        if (tokens == null || tokens.length < 6) {
            return Optional.empty();
        }
        try {
            BlockPos a = new BlockPos(Integer.parseInt(tokens[0]), Integer.parseInt(tokens[1]),
                    Integer.parseInt(tokens[2]));
            BlockPos b = new BlockPos(Integer.parseInt(tokens[3]), Integer.parseInt(tokens[4]),
                    Integer.parseInt(tokens[5]));
            return Optional.of(new Corners(a, b));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static Optional<Direction> directionByName(String raw) {
        try {
            return Optional.of(Direction.valueOf(raw.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * 门面必须是竖直的：朝向为上下时 {@code axisW = up × normal} 退化成零向量，
     * 归一化会得到 NaN 并污染存档里的几何。
     */
    public static boolean isUsableFacing(Direction facing) {
        return facing != null && facing.getAxis().isHorizontal();
    }

    /** 短码：UUID 的前 8 位十六进制。 */
    public static String shortId(UUID id) {
        return id.toString().substring(0, SHORT_ID_LENGTH);
    }

    /**
     * 按短码/前缀匹配门 id。
     *
     * <p>用户手上通常只有 list 打出来的 8 位短码，所以必须支持前缀；但前缀可能同时命中多扇门，
     * 这种情况必须报冲突而不是随便挑一扇删掉。
     */
    public static IdLookup matchIdPrefix(String token, Collection<UUID> ids) {
        if (!HEX_PREFIX.matcher(normalizeIdToken(token)).matches()) {
            return new IdLookup(IdLookupStatus.INVALID, null);
        }
        List<UUID> matches = matchingIds(token, ids);
        if (matches.size() == 1) {
            return new IdLookup(IdLookupStatus.MATCHED, matches.get(0));
        }
        return new IdLookup(matches.isEmpty() ? IdLookupStatus.NOT_FOUND : IdLookupStatus.AMBIGUOUS, null);
    }

    /** 所有以该前缀开头的门 id；令牌非法时返回空表（{@link #matchIdPrefix} 负责区分“非法”与“没匹配到”）。 */
    public static List<UUID> matchingIds(String token, Collection<UUID> ids) {
        String prefix = normalizeIdToken(token);
        if (!HEX_PREFIX.matcher(prefix).matches() || ids == null) {
            return List.of();
        }
        return ids.stream()
                .filter(id -> id.toString().replace("-", "").startsWith(prefix))
                .collect(Collectors.toList());
    }

    /** 统一大小写并去掉连字符，让 "1A2B-3C4D" 与 "1a2b3c4d" 等价。 */
    private static String normalizeIdToken(String token) {
        return token == null ? "" : token.trim().toLowerCase(Locale.ROOT).replace("-", "");
    }

    /**
     * 一行一扇门：短码、两侧维度、两侧坐标、门尺寸。
     *
     * <p>尺寸只打印 A 侧：v1 两侧恒等，重复打印只是噪声。
     */
    public static String formatLinkLine(PortalLink link) {
        return shortId(link.id())
                + " " + link.dimA().location()
                + " " + formatPosition(link.a().localOrigin())
                + " -> " + link.dimB().location()
                + " " + formatPosition(link.b().localOrigin())
                + " " + formatSize(link.a());
    }

    /** 两侧维度不同即为跨维度门；v1 里这种门要跨世界传送，排障时最容易出问题。 */
    public static boolean isCrossDimension(PortalLink link) {
        return !link.dimA().equals(link.dimB());
    }

    /**
     * list 专用的行格式：在 {@link #formatLinkLine} 之后补一个 {@code *cross*} 标记。
     *
     * <p>标记只加在 list 行上：create/settarget 的确认行紧挨着结果前缀、只有一行，保持固定排版；
     * 而 list 往往几十行连排，需要一眼扫出跨维度门。两个函数都保留，既有断言的输出也不受影响。
     */
    public static String formatListLine(PortalLink link) {
        return isCrossDimension(link) ? formatLinkLine(link) + " *cross*" : formatLinkLine(link);
    }

    private static String formatPosition(Vector3d p) {
        return String.format(Locale.ROOT, "(%.1f, %.1f, %.1f)", p.x, p.y, p.z);
    }

    private static String formatSize(PortalEndpoint endpoint) {
        return String.format(Locale.ROOT, "%.1fx%.1f", endpoint.width(), endpoint.height());
    }

    /**
     * 只替换端点原点，坐标系/门面轴/尺寸原样保留。
     *
     * <p>用 record 构造函数而不是 {@link PortalEndpoint#world}：B 端点可能挂在子层级（飞船）上，
     * 换成 {@code world()} 会把它从子层级坐标系里摘出来，位置与渲染都会错位。
     */
    public static PortalEndpoint withOrigin(PortalEndpoint current, Vector3d origin) {
        return new PortalEndpoint(current.space(), origin, current.axisW(), current.axisH(),
                current.width(), current.height());
    }

    /** 方块坐标 → 方块中心，与 create 的 {@code + 0.5} 约定一致；不同约定写出的坐标会对不上。 */
    private static Vector3d blockCenter(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    private static int assignLegacy(CommandSourceStack source, UUID id, ServerPlayer owner) {
        var links = AeroPortals.links();
        if (links == null || !source.hasPermission(2)) return 0;
        int count = links.data().assignUnowned(id, owner.getUUID());
        if (count == 0) {
            source.sendFailure(Component.literal("Unknown link or an owner already exists. Use the full link UUID."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("Assigned " + count + " link(s) for " + id
                + " to " + owner.getGameProfile().getName()), true);
        return count;
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("aeroportal")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("create")
                        .then(Commands.argument("coords", StringArgumentType.greedyString())
                                .executes(AeroPortalsCommand::create)))
                .then(Commands.literal("list").executes(AeroPortalsCommand::list))
                .then(Commands.literal("assignlegacy")
                        .requires(source -> source.hasPermission(2))
                        .then(Commands.argument("link", UuidArgument.uuid())
                                .then(Commands.argument("owner", EntityArgument.player())
                                        .executes(ctx -> assignLegacy(ctx.getSource(),
                                                UuidArgument.getUuid(ctx, "link"),
                                                EntityArgument.getPlayer(ctx, "owner"))))))
                // remove 三种用法：
                //   remove             → 拆准星指向（其次脚下最近）的那扇门，只解绑，对侧留作单向通道
                //   remove cascade     → 同上，但把对侧那条记录一起删掉
                //   remove <id> [...]  → 按短码删；不带后缀时保持旧行为（整组双向门一起删）
                // 字面量 "cascade" 排在 <id> 之前：brigadier 优先匹配字面量，而 id 只接受十六进制前缀，
                // 所以 "cascade" 永远不会被当成一个 id。
                .then(Commands.literal("remove")
                        .executes(ctx -> removeTargeted(ctx, false))
                        .then(Commands.literal("cascade")
                                .executes(ctx -> removeTargeted(ctx, true)))
                        .then(Commands.argument("id", StringArgumentType.word())
                                .executes(ctx -> removeById(ctx, true))
                                .then(Commands.literal("cascade")
                                        .executes(ctx -> removeById(ctx, true)))
                                .then(Commands.literal("unbind")
                                        .executes(ctx -> removeById(ctx, false)))))
                // clear 按半径清场；不给半径就是整个当前维度。批量清场一律级联：
                // 玩家要的是"这片区域没有门了"，留下半组单向通道只会变成新的排障负担。
                .then(Commands.literal("clear")
                        .executes(ctx -> clear(ctx, -1.0))
                        .then(Commands.argument("radius", DoubleArgumentType.doubleArg(0.0, 1024.0))
                                .executes(ctx -> clear(ctx, DoubleArgumentType.getDouble(ctx, "radius")))))
                // 维度与坐标都塞进 greedyString 再自己切：settarget 的参数个数是 1 或 4，
                // brigadier 里声明成可选组会导致 "给一半" 在语法层就被判为不完整，拿不到我们想要的 usage 文案
                .then(Commands.literal("settarget")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(Commands.argument("args", StringArgumentType.greedyString())
                                        .executes(AeroPortalsCommand::setTarget)))));
    }

    private static int create(CommandContext<CommandSourceStack> ctx) {
        String raw = StringArgumentType.getString(ctx, "coords");
        ResourceKey<Level> executorDim = ctx.getSource().getLevel().dimension();
        Optional<CrossDimCreateArgs> parsed =
                parseCreateCrossDimension(raw.trim().split("\\s+"), executorDim);
        if (parsed.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(
                    "usage: /aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]"));
            return 0;
        }
        CrossDimCreateArgs args = parsed.get();
        if (!isUsableFacing(args.facing())) {
            ctx.getSource().sendFailure(Component.literal(
                    "facing must be horizontal (north/south/east/west); up/down cannot span a gate"));
            return 0;
        }
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            ctx.getSource().sendFailure(Component.literal("no server"));
            return 0;
        }
        // 解析阶段只校验了字符串，这里必须确认维度真的存在：否则会存下一条永远传送不过去的门
        if (ctx.getSource().getServer().getLevel(args.dimA()) == null) {
            ctx.getSource().sendFailure(Component.literal("unknown dimension: " + args.dimA().location()));
            return 0;
        }
        if (ctx.getSource().getServer().getLevel(args.dimB()) == null) {
            ctx.getSource().sendFailure(Component.literal("unknown dimension: " + args.dimB().location()));
            return 0;
        }

        Vector3d normal = new Vector3d(args.facing().getNormal().getX(),
                args.facing().getNormal().getY(), args.facing().getNormal().getZ());
        Vector3d axisH = new Vector3d(0, 1, 0);
        Vector3d axisW = new Vector3d(axisH).cross(normal).normalize();

        PortalEndpoint a = PortalEndpoint.world(
                new Vector3d(args.a().getX() + 0.5, args.a().getY() + 0.5, args.a().getZ() + 0.5),
                axisW, axisH, DEFAULT_WIDTH, DEFAULT_HEIGHT);
        PortalEndpoint b = PortalEndpoint.world(
                new Vector3d(args.b().getX() + 0.5, args.b().getY() + 0.5, args.b().getZ() + 0.5),
                axisW, axisH, DEFAULT_WIDTH, DEFAULT_HEIGHT);

        PortalLinkManager.PortalPair pair = links.createPair(a, b, args.dimA(), args.dimB());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "created " + formatLinkLine(pair.forward()) + " [pair=" + shortId(pair.pairId()) + "]"), false);
        return 1;
    }

    private static int list(CommandContext<CommandSourceStack> ctx) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        Collection<PortalLink> all = links.all();
        if (all.isEmpty()) {
            ctx.getSource().sendSuccess(() -> Component.literal("no portals"), false);
            return 0;
        }
        for (PortalLink link : all) {
            String line = formatListLine(link) + " [" + link.id() + "]";
            ctx.getSource().sendSuccess(() -> Component.literal(line), false);
        }
        return all.size();
    }

    /**
     * 短码没唯一命中时打印统一错误；返回 true 表示 {@code lookup.id()} 可用。
     *
     * <p>remove 与 settarget 共用同一套反馈：两条命令对“写错/没找到/有歧义”的措辞必须一致，
     * 否则玩家得先猜是哪条命令的解析规则不同。
     */
    private static boolean resolveLookupOrReport(CommandContext<CommandSourceStack> ctx, String token,
                                                 List<UUID> ids, IdLookup lookup) {
        switch (lookup.status()) {
            case INVALID -> ctx.getSource().sendFailure(Component.literal(
                    "invalid id: expected 1-32 hex characters, e.g. 1a2b3c4d"));
            case NOT_FOUND -> ctx.getSource().sendFailure(
                    Component.literal("no portal matches '" + token + "'"));
            case AMBIGUOUS -> {
                // 冲突时报完整 UUID：候选的 8 位短码此刻必然相同，只列短码等于什么都没说
                List<UUID> candidates = matchingIds(token, ids);
                String shown = candidates.stream().limit(4).map(UUID::toString)
                        .collect(Collectors.joining(", "));
                ctx.getSource().sendFailure(Component.literal("ambiguous id '" + token + "' matches "
                        + candidates.size() + " portals: " + shown + (candidates.size() > 4 ? ", ..." : "")));
            }
            case MATCHED -> {
                return true;
            }
        }
        return false;
    }

    /**
     * 拆准星指向（其次脚下最近）的那扇门。
     *
     * <p>目标由<b>服务端</b>重新瞄准（{@link PortalRemovalService#resolveTarget}）：
     * 指令执行点与玩家眼位可能差一 tick，客户端上报的命中点只会引入不一致。
     */
    private static int removeTargeted(CommandContext<CommandSourceStack> ctx, boolean cascade) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            ctx.getSource().sendFailure(Component.literal("no server"));
            return 0;
        }
        ServerPlayer player;
        try {
            player = ctx.getSource().getPlayerOrException();
        } catch (CommandSyntaxException noPlayer) {
            // 准星/脚位是玩家概念：命令方块与控制台没有"指向"，不能拿执行位置猜一扇门删掉
            ctx.getSource().sendFailure(
                    Component.literal("this form needs a player (crosshair / feet targeting)"));
            return 0;
        }
        Optional<PortalRemovalService.Outcome> outcome = PortalRemovalService.removeTargeted(player, cascade);
        if (outcome.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(
                    "no portal in your crosshair or within "
                            + (int) PortalTargeting.DEFAULT_NEAREST_RADIUS + " blocks of your feet"));
            return 0;
        }
        PortalRemovalService.Outcome result = outcome.get();
        String suffix = result.unboundCounterpart()
                ? " (unbound: the opposite gate stays as a one-way exit; add 'cascade' to delete it too)"
                : " (both directions removed)";
        ctx.getSource().sendSuccess(() -> Component.literal(
                "removed " + result.removedCount() + " link(s)" + suffix), false);
        return 1;
    }

    /** 按短码/前缀删门；{@code cascade=false} 只解绑，{@code true} 删整组双向门。 */
    private static int removeById(CommandContext<CommandSourceStack> ctx, boolean cascade) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        String token = StringArgumentType.getString(ctx, "id");
        List<UUID> ids = links.all().stream().map(PortalLink::id).toList();
        IdLookup lookup = matchIdPrefix(token, ids);
        // 支持既可以用单侧 linkId、也可以直接用 pairId 删掉整对双向门
        if (lookup.status() == IdLookupStatus.NOT_FOUND) {
            List<UUID> pairIds = links.all().stream().map(PortalLink::pairId).distinct().toList();
            IdLookup pairLookup = matchIdPrefix(token, pairIds);
            if (pairLookup.status() != IdLookupStatus.NOT_FOUND) {
                lookup = pairLookup;
                ids = pairIds;
            }
        }
        if (!resolveLookupOrReport(ctx, token, ids, lookup)) {
            return 0;
        }
        // resolveLookupOrReport 只在 MATCHED 时放行，所以这里的 id 必然非空
        UUID id = lookup.id();
        PortalRemovalService.Outcome outcome = PortalRemovalService.remove(
                ctx.getSource().getServer(), links, id, cascade);
        if (outcome.removedCount() == 0) {
            ctx.getSource().sendFailure(Component.literal("not found"));
            return 0;
        }
        ctx.getSource().sendSuccess(
                () -> Component.literal("removed " + outcome.removedCount() + " link(s) for "
                        + shortId(id) + " (" + id + ")"
                        + (outcome.unboundCounterpart() ? " — opposite gate left as a one-way exit" : "")),
                false);
        return 1;
    }

    /**
     * 按半径清场；{@code radius < 0} 表示整个当前维度。
     *
     * <p>计数口径是"清掉了几扇门"，不是"删了几条记录"：双向门删两条记录但只算一扇门。
     */
    private static int clear(CommandContext<CommandSourceStack> ctx, double radius) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            ctx.getSource().sendFailure(Component.literal("no server"));
            return 0;
        }
        ServerPlayer player;
        try {
            player = ctx.getSource().getPlayerOrException();
        } catch (CommandSyntaxException noPlayer) {
            ctx.getSource().sendFailure(
                    Component.literal("this form needs a player (radius is measured from you)"));
            return 0;
        }
        int cleared = PortalRemovalService.clear(player, radius);
        String scope = radius < 0.0
                ? player.level().dimension().location().toString()
                : String.format(Locale.ROOT, "%.1f blocks around you in %s", radius,
                        player.level().dimension().location());
        ctx.getSource().sendSuccess(
                () -> Component.literal("cleared " + cleared + " portal(s) in " + scope), false);
        return cleared;
    }

    /**
     * 把门的 B 端点改到新维度（可选同时改坐标）。
     *
     * <p>只动 B 侧：A 端点、门的朝向/尺寸、A 侧维度都保持原样，玩家看到的还是同一扇门，
     * 只是它现在通往别处。
     *
     * <p>实现上刻意不新增 {@link PortalLinkManager} 方法（这个改动只允许碰本文件）：
     * 只能 remove(旧 id) + create(新 A, 新 B, dimA, 新 dimB)，代价是 UUID 与短码都会变，
     * 所以结果里必须把新短码直接打给玩家。
     */
    private static int setTarget(CommandContext<CommandSourceStack> ctx) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            ctx.getSource().sendFailure(Component.literal("no server"));
            return 0;
        }
        String token = StringArgumentType.getString(ctx, "id");
        String raw = StringArgumentType.getString(ctx, "args");
        Optional<SetTargetArgs> parsed = parseSetTarget(raw.trim().split("\\s+"));
        if (parsed.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(
                    "usage: /aeroportal settarget <id> <dimension> [x y z]"));
            return 0;
        }
        SetTargetArgs args = parsed.get();

        List<UUID> ids = links.all().stream().map(PortalLink::id).toList();
        IdLookup lookup = matchIdPrefix(token, ids);
        if (!resolveLookupOrReport(ctx, token, ids, lookup)) {
            return 0;
        }
        UUID oldId = lookup.id();
        Optional<PortalLink> existingLookup = links.get(oldId);
        if (existingLookup.isEmpty()) {
            // 刚查到就没了：不能沿用 remove 的 "not found"，那会让玩家以为短码写错了
            ctx.getSource().sendFailure(
                    Component.literal("portal vanished before it could be retargeted"));
            return 0;
        }
        PortalLink existing = existingLookup.get();

        // 与 create 一样：解析阶段只校验字符串，维度是否真的存在要在这里查注册表，
        // 否则会存下一条永远传送不过去的门
        if (ctx.getSource().getServer().getLevel(args.dimB()) == null) {
            ctx.getSource().sendFailure(Component.literal("unknown dimension: " + args.dimB().location()));
            return 0;
        }

        // 没给坐标就原样保留 B 端点（连子层级坐标系一起保留）：只换维度，门在目标世界的落点不变
        PortalEndpoint newB = args.coords() == null
                ? existing.b()
                : withOrigin(existing.b(), blockCenter(args.coords()));

        int removedCount = links.removePair(existing.pairId());
        if (removedCount <= 0) {
            ctx.getSource().sendFailure(Component.literal("could not remove " + shortId(oldId)));
            return 0;
        }
        PortalLink created;
        try {
            created = links.createPair(existing.a(), newB, existing.dimA(), args.dimB()).forward();
        } catch (RuntimeException e) {
            // removePair + createPair 不是原子的：createPair 抛异常时旧门已经不在表里了。
            // 用原参数把双向门建回去——哪怕 id 再换一次，也比丢一扇门好
            links.createPair(existing.a(), existing.b(), existing.dimA(), existing.dimB());
            ctx.getSource().sendFailure(Component.literal("retarget failed (" + e.getMessage()
                    + "); original portal restored with a new id"));
            return 0;
        }

        UUID newId = created.id();
        ctx.getSource().sendSuccess(
                () -> Component.literal("retargeted " + shortId(oldId) + " -> " + formatLinkLine(created)), false);
        // 玩家必须马上知道短码变了，否则接下来 list/remove 还会拿旧短码去查
        ctx.getSource().sendSuccess(() -> Component.literal(
                "note: changing the target rebuilds the link, so its id changed: "
                        + shortId(oldId) + " -> " + shortId(newId) + " (use the new short id)"), false);
        return 1;
    }
}
