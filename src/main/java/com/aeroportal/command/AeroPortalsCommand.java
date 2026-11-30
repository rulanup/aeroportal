package com.aeroportal.command;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** 调试用命令：手工建门/列门/删门。 */
public final class AeroPortalsCommand {

    public static final double DEFAULT_WIDTH = 2.0;
    public static final double DEFAULT_HEIGHT = 3.0;

    public record CreateArgs(BlockPos a, BlockPos b, Direction facing) {
    }

    private AeroPortalsCommand() {
    }

    /** 纯解析，便于单测：六个整数 + 可选朝向。 */
    public static Optional<CreateArgs> parseCreate(String[] tokens) {
        if (tokens.length < 6) {
            return Optional.empty();
        }
        try {
            BlockPos a = new BlockPos(Integer.parseInt(tokens[0]), Integer.parseInt(tokens[1]), Integer.parseInt(tokens[2]));
            BlockPos b = new BlockPos(Integer.parseInt(tokens[3]), Integer.parseInt(tokens[4]), Integer.parseInt(tokens[5]));
            Direction facing = tokens.length >= 7 ? byName(tokens[6]) : Direction.NORTH;
            return Optional.of(new CreateArgs(a, b, facing));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static Direction byName(String raw) {
        try {
            return Direction.valueOf(raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Direction.NORTH;
        }
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("aeroportal")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("create")
                        .then(Commands.argument("coords", StringArgumentType.greedyString())
                                .executes(AeroPortalsCommand::create)))
                .then(Commands.literal("list").executes(AeroPortalsCommand::list))
                .then(Commands.literal("remove")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .executes(AeroPortalsCommand::remove))));
    }

    private static int create(CommandContext<CommandSourceStack> ctx) {
        String raw = StringArgumentType.getString(ctx, "coords");
        Optional<CreateArgs> parsed = parseCreate(raw.trim().split("\\s+"));
        if (parsed.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal("usage: /aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing]"));
            return 0;
        }
        CreateArgs args = parsed.get();
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            ctx.getSource().sendFailure(Component.literal("no server"));
            return 0;
        }
        Vector3d normal = new Vector3d(parsed.get().facing().getNormal().getX(),
                parsed.get().facing().getNormal().getY(), parsed.get().facing().getNormal().getZ());
        Vector3d axisH = new Vector3d(0, 1, 0);
        Vector3d axisW = new Vector3d(axisH).cross(normal).normalize();

        PortalEndpoint a = PortalEndpoint.world(
                new Vector3d(args.a().getX() + 0.5, args.a().getY() + 0.5, args.a().getZ() + 0.5),
                axisW, axisH, DEFAULT_WIDTH, DEFAULT_HEIGHT);
        PortalEndpoint b = PortalEndpoint.world(
                new Vector3d(args.b().getX() + 0.5, args.b().getY() + 0.5, args.b().getZ() + 0.5),
                axisW, axisH, DEFAULT_WIDTH, DEFAULT_HEIGHT);

        PortalLink link = links.create(a, b, Level.OVERWORLD, Level.OVERWORLD);
        ctx.getSource().sendSuccess(() -> Component.literal("created " + link.id()
                + " A=" + args.a().toShortString() + " facing=" + args.facing()
                + " B=" + args.b().toShortString()), false);
        return 1;
    }

    private static int list(CommandContext<CommandSourceStack> ctx) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        links.all().forEach(link -> ctx.getSource().sendSuccess(
                () -> Component.literal(link.id() + " " + link.dimA().location() + " -> " + link.dimB().location()), false));
        return links.all().size();
    }

    private static int remove(CommandContext<CommandSourceStack> ctx) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        try {
            boolean removed = links.remove(UUID.fromString(StringArgumentType.getString(ctx, "id")));
            ctx.getSource().sendSuccess(() -> Component.literal(removed ? "removed" : "not found"), false);
            return removed ? 1 : 0;
        } catch (IllegalArgumentException e) {
            ctx.getSource().sendFailure(Component.literal("invalid uuid"));
            return 0;
        }
    }
}
