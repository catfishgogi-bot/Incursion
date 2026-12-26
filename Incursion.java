package com.incursion;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public class Incursion implements ModInitializer {
    private static final int DIA = 24000;
    private static final int FINAL = 3 * DIA;        // colisión: 60 minutos de juego
    private static final int INICIO_MUNDO = 2 * DIA; // al empezar el día 3 aparece el mundo
    private static final int RADIO_MAX = 96;         // radio de destrucción
    private static final int PASO = 4;               // tamaño de cada pieza del mundo invertido

    private int tiempo;
    private boolean terminado;
    private boolean mundoCreado;
    private int espera;
    private int radio = -1; // -1 = no hay onda expansiva
    private BlockPos centro;
    private double baseY;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::cargar);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::guardar);
        ServerTickEvents.END_SERVER_TICK.register(this::tick);

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> dispatcher.register(
            Commands.literal("incursion")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("dia1").executes(c -> saltar(c.getSource().getServer(), 0)))
                .then(Commands.literal("dia2").executes(c -> saltar(c.getSource().getServer(), DIA)))
                .then(Commands.literal("dia3").executes(c -> saltar(c.getSource().getServer(), INICIO_MUNDO)))
                .then(Commands.literal("final").executes(c -> saltar(c.getSource().getServer(), FINAL - 600)))
        ));
    }

    private int saltar(MinecraftServer server, int nuevo) {
        limpiar(server);
        tiempo = nuevo;
        terminado = false;
        mundoCreado = false;
        radio = -1;
        espera = 0;
        return 1;
    }

    private void tick(MinecraftServer server) {
        ServerLevel mundo = server.overworld();
        if (mundo.players().isEmpty()) return;
        ServerPlayer jugador = mundo.players().get(0);

        if (radio >= 0) {
            onda(server, mundo);
            return;
        }
        if (terminado) return;

        // Espera a que carguen los chunks y borra restos de una sesión anterior
        if (espera < 100) {
            if (++espera == 100) limpiar(server);
            return;
        }

        tiempo++;

        if (tiempo >= FINAL) {
            limpiar(server);
            centro = jugador.blockPosition();
            radio = 0;
        } else if (tiempo >= INICIO_MUNDO) {
            if (!mundoCreado) {
                limpiar(server);
                crearMundo(server, mundo, jugador.blockPosition());
            } else if (tiempo % 20 == 0) {
                moverMundo(server);
            }
        } else if (tiempo % 200 == 0 || espera == 100) {
            espera++;
            crearPlaneta(server, jugador.blockPosition());
        }

        if (tiempo % 200 == 0) guardar(server);
    }

    // ---------- Planeta lejano (días 1 y 2) ----------
    private void crearPlaneta(MinecraftServer server, BlockPos p) {
        cmd(server, "kill @e[tag=inc_planeta]");
        double avance = (double) tiempo / INICIO_MUNDO;
        double r = 4 + 26 * avance;
        double cx = p.getX() + 90;
        double cy = 270 - 30 * avance;
        double cz = p.getZ();
        int capas = 9;
        double alto = 2 * r / capas;
        for (int i = 0; i < capas; i++) {
            double y = -r + alto * i;
            double medio = y + alto / 2;
            double ancho = 2 * Math.sqrt(r * r - medio * medio);
            String bloque = (i % 3 == 0) ? "blue_concrete" : (i % 3 == 1) ? "green_concrete" : "moss_block";
            pieza(server, "inc_planeta", cx - ancho / 2, cy + y, cz - ancho / 2,
                  "minecraft:" + bloque, ancho, alto, ancho, false);
        }
    }

    // ---------- Mundo invertido (día 3) ----------
    private void crearMundo(MinecraftServer server, ServerLevel mundo, BlockPos p) {
        mundoCreado = true;
        baseY = alturaActual();
        int mar = mundo.getSeaLevel();
        String[] mobs = {"cow", "pig", "sheep", "zombie", "creeper"};
        int n = 0;

        for (int dx = -64; dx < 64; dx += PASO) {
            for (int dz = -64; dz < 64; dz += PASO) {
                int x = p.getX() + dx;
                int z = p.getZ() + dz;
                if (!mundo.hasChunk(x >> 4, z >> 4)) continue;

                int y = mundo.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
                BlockState estado = mundo.getBlockState(pos);
                boolean arbol = false;
                while (pos.getY() > mundo.getMinY()
                        && (estado.isAir() || estado.is(BlockTags.LEAVES) || estado.is(BlockTags.LOGS))) {
                    arbol = true;
                    pos.move(0, -1, 0);
                    estado = mundo.getBlockState(pos);
                }

                String id = estado.getFluidState().is(FluidTags.WATER)
                        ? "minecraft:blue_concrete"
                        : BuiltInRegistries.BLOCK.getKey(estado.getBlock()).toString();
                double relieve = Math.max(-2, Math.min(100, pos.getY() - mar));
                double superficie = baseY - relieve;

                pieza(server, "inc_mundo", x, baseY + 6, z, id, PASO, 6 + relieve, PASO, true);

                // Árboles colgando hacia abajo
                if (arbol && (dx + dz) % 8 == 0) {
                    pieza(server, "inc_mundo", x + 1.5, superficie, z + 1.5, "minecraft:oak_log", 1, 5, 1, true);
                    pieza(server, "inc_mundo", x, superficie - 4, z, "minecraft:oak_leaves", 4, 3, 4, true);
                } else if (++n % 37 == 0) {
                    // "Dinnerbone" hace que Minecraft dibuje al mob de cabeza
                    cmd(server, String.format(Locale.ROOT,
                        "summon minecraft:%s %.2f %.2f %.2f {Tags:[\"inc\",\"inc_mundo\"],NoAI:1b,NoGravity:1b,"
                        + "Silent:1b,Invulnerable:1b,PersistenceRequired:1b,CustomName:\"Dinnerbone\"}",
                        mobs[(n / 37) % mobs.length], x + 2.0, superficie - 2, z + 2.0));
                }
            }
        }
    }

    private double alturaActual() {
        double avance = (double) (tiempo - INICIO_MUNDO) / (FINAL - INICIO_MUNDO);
        return 290 - 160 * avance;
    }

    private void moverMundo(MinecraftServer server) {
        double nueva = alturaActual();
        cmd(server, String.format(Locale.ROOT,
            "execute as @e[tag=inc_mundo] at @s run tp @s ~ ~%.3f ~", nueva - baseY));
        baseY = nueva;
    }

    // ---------- Colisión y onda expansiva ----------
    private void onda(MinecraftServer server, ServerLevel mundo) {
        radio++;
        int cx = centro.getX();
        int cz = centro.getZ();

        if (radio == 1 || radio % 8 == 0) {
            for (int i = 0; i < 12; i++) {
                double a = i * Math.PI / 6;
                int x = cx + (int) (Math.cos(a) * radio);
                int z = cz + (int) (Math.sin(a) * radio);
                cmd(server, "particle minecraft:explosion_emitter " + x + " " + (centro.getY() + 3) + " " + z
                        + " 2 2 2 0 2 force");
                cmd(server, "playsound minecraft:entity.generic.explode master @a " + x + " " + centro.getY()
                        + " " + z + " 8 0.6");
            }
        }

        for (int dx = -radio; dx <= radio; dx++) {
            for (int dz = -radio; dz <= radio; dz++) {
                double d = Math.sqrt(dx * dx + dz * dz);
                if (d > radio || d <= radio - 1) continue;
                int x = cx + dx;
                int z = cz + dz;
                if (!mundo.hasChunk(x >> 4, z >> 4)) continue;

                int top = mundo.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                int fondo = centro.getY() - (int) (24 * (1 - d / RADIO_MAX)) - mundo.random.nextInt(3);
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                for (int y = top; y > fondo && y > mundo.getMinY(); y--) {
                    pos.set(x, y, z);
                    if (!mundo.getBlockState(pos).is(Blocks.BEDROCK)) {
                        mundo.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
        }

        cmd(server, "execute positioned " + cx + " " + centro.getY() + " " + cz
                + " run kill @e[distance=.." + radio + ",type=!minecraft:item]");

        if (radio >= RADIO_MAX) {
            radio = -1;
            terminado = true;
            guardar(server);
        }
    }

    // ---------- Utilidades ----------
    private void pieza(MinecraftServer server, String tag, double x, double y, double z,
                       String bloque, double sx, double sy, double sz, boolean invertida) {
        // Girar 180° en X pone el bloque de cabeza: cuelga desde y hacia abajo
        String giro = invertida ? "[1f,0f,0f,0f]" : "[0f,0f,0f,1f]";
        double tz = invertida ? sz : 0;
        cmd(server, String.format(Locale.ROOT,
            "summon minecraft:block_display %.2f %.2f %.2f {Tags:[\"inc\",\"%s\"],block_state:{Name:\"%s\"},"
            + "transformation:{left_rotation:%s,right_rotation:[0f,0f,0f,1f],translation:[0f,0f,%.2ff],"
            + "scale:[%.2ff,%.2ff,%.2ff]},view_range:10f,teleport_duration:20,brightness:{sky:15,block:15}}",
            x, y, z, tag, bloque, giro, tz, sx, sy, sz));
    }

    private void cmd(MinecraftServer server, String comando) {
        server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withSuppressedOutput(), comando);
    }

    private void limpiar(MinecraftServer server) {
        cmd(server, "kill @e[tag=inc]");
    }

    private Path archivo(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("incursion.txt");
    }

    private void cargar(MinecraftServer server) {
        tiempo = 0;
        terminado = false;
        mundoCreado = false;
        espera = 0;
        radio = -1;
        try {
            if (Files.exists(archivo(server))) {
                String[] datos = Files.readString(archivo(server)).trim().split(",");
                tiempo = Integer.parseInt(datos[0]);
                terminado = Boolean.parseBoolean(datos[1]);
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[Incursion] No se pudo leer el progreso: " + e);
        }
    }

    private void guardar(MinecraftServer server) {
        try {
            Files.writeString(archivo(server), tiempo + "," + terminado);
        } catch (IOException e) {
            System.err.println("[Incursion] No se pudo guardar el progreso: " + e);
        }
    }
}
