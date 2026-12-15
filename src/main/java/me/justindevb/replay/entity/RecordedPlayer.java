package me.justindevb.replay.entity;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.pose.EntityPose;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import com.github.retrooper.packetevents.util.Vector3i;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import me.justindevb.replay.Replay;
import me.justindevb.replay.recording.TimelineEvent;
import me.justindevb.replay.util.io.SerializedItemData;
import me.justindevb.replay.util.spawning.SpawnFakePlayer;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import java.util.*;

public class RecordedPlayer extends RecordedEntity {
    private final String name;
    private boolean sneaking = false;
    private boolean sprinting = false;

    private byte metadataFlags = 0x00;

    private boolean spawned = false;
    private double pendingHealth = -1;
    private final UUID uuid;
    private UUID fakeProfileUuid;

    private ItemStack lastMainHand = null;
    private ItemStack lastOffHand = null;
    private final ItemStack[] lastArmor = new ItemStack[] {
            new ItemStack(Material.AIR),
            new ItemStack(Material.AIR),
            new ItemStack(Material.AIR),
            new ItemStack(Material.AIR)
    };


    private TimelineEvent.InventoryStorageUpdate currentStorage;
    private TimelineEvent.EquipmentStateUpdate currentEquipment;


    protected RecordedPlayer(UUID uuid, String name, EntityType type, Player viewer) {
        super(uuid, type, viewer);
        this.name = name;
        this.uuid = uuid;
    }

    @Override
    public void spawn(Location location) {
        currentLocation = location;
        SpawnFakePlayer fakePlayer = new SpawnFakePlayer(uuid, name, location, viewer, super.fakeEntityId, () -> {
            if (isDestroyed()) return;
            this.spawned = true;
            sendMetadata();
            if (currentLocation != location) moveTo(currentLocation);
            if (pendingHealth >= 0) updateHealth(pendingHealth);
        }, () -> !isDestroyed());
        this.fakeProfileUuid = fakePlayer.getFakeUuid();
    }

    @Override
    public void updateHealth(double health) {
        if (health < 0) return;
        if (spawned) super.updateHealth(health);
        else pendingHealth = health;
    }

    private void sendMetadata() {
        if (!spawned) return;
        EntityData<Byte> flagsData = new EntityData<>(0, EntityDataTypes.BYTE, metadataFlags);
        WrapperPlayServerEntityMetadata metadata = new WrapperPlayServerEntityMetadata(fakeEntityId, Collections.singletonList(flagsData));
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, metadata);

        if (currentEquipment != null) {
            // Reset last-known state so equipment packets are re-sent now that
            // the client has had time to process the entity spawn.
            lastMainHand = null;
            lastOffHand = null;
            Arrays.fill(lastArmor, new ItemStack(Material.AIR));
            showEquipmentState(currentEquipment);
        }
    }

    public void setPose(Pose pose) {
        EntityData<EntityPose> poseData = new EntityData<>(6, EntityDataTypes.ENTITY_POSE, EntityPose.valueOf(pose.name()));
        WrapperPlayServerEntityMetadata metadata = new WrapperPlayServerEntityMetadata(
                fakeEntityId,
                Collections.singletonList(poseData)
        );

        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, metadata);
    }

    @Override
    public void moveTo(Location loc) {
        WrapperPlayServerEntityTeleport tp = new WrapperPlayServerEntityTeleport(
                fakeEntityId,
                SpigotConversionUtil.fromBukkitLocation(loc),
                true
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, tp);

        byte headYaw = (byte) ((loc.getYaw() * 256f) / 360f);
        WrapperPlayServerEntityHeadLook headLook = new WrapperPlayServerEntityHeadLook(fakeEntityId, headYaw);
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, headLook);
        super.currentLocation = loc;
    }

    public UUID getUuid() {
        return uuid;
    }

    public UUID getFakeProfileUuid() {
        return fakeProfileUuid;
    }

    public String getName() {
        return name;
    }

    public void updateStorage(TimelineEvent.InventoryStorageUpdate snapshot) {
        currentStorage = snapshot;
    }

    public void updateEquipment(TimelineEvent.EquipmentStateUpdate change) {
        currentEquipment = change;

        if (!spawned) return;

        showEquipmentState(change);
    }

    public void showEquipmentState(TimelineEvent.EquipmentStateUpdate state) {
        List<Equipment> packets = new ArrayList<>();
        boolean changed = false;

        ItemStack mainHand = toItemStack(state.mainHand());
        if (!areItemsEqual(mainHand, lastMainHand)) {
            lastMainHand = mainHand != null ? mainHand.clone() : new ItemStack(Material.AIR);
            changed = true;
        }

        ItemStack offHand = toItemStack(state.offHand());
        if (!areItemsEqual(offHand, lastOffHand)) {
            lastOffHand = offHand != null ? offHand.clone() : new ItemStack(Material.AIR);
            changed = true;
        }
        EquipmentSlot[] armorSlots = {
                EquipmentSlot.BOOTS,
                EquipmentSlot.LEGGINGS,
                EquipmentSlot.CHEST_PLATE,
                EquipmentSlot.HELMET
        };

        List<SerializedItemData> rawArmorList = state.armor();

        if (rawArmorList != null) {
            for (int i = 0; i < armorSlots.length; i++) {
                ItemStack armorItem = extractArmor(rawArmorList, i);

                if (!areItemsEqual(armorItem, lastArmor[i])) {
                    lastArmor[i] = armorItem != null ? armorItem.clone() : new ItemStack(Material.AIR);
                    changed = true;
                }
            }
        }

        if (!changed) return;

        packets.add(new Equipment(
                EquipmentSlot.MAIN_HAND,
                SpigotConversionUtil.fromBukkitItemStack(lastMainHand)
        ));

        packets.add(new Equipment(
                EquipmentSlot.OFF_HAND,
                SpigotConversionUtil.fromBukkitItemStack(lastOffHand)
        ));

        for (int i = 0; i < armorSlots.length; i++) {
            packets.add(new Equipment(
                    armorSlots[i],
                    SpigotConversionUtil.fromBukkitItemStack(lastArmor[i])
            ));
        }

        WrapperPlayServerEntityEquipment packet =
                new WrapperPlayServerEntityEquipment(fakeEntityId, packets);

        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, packet);
    }

    private ItemStack extractArmor(List<SerializedItemData> rawArmorList, int index) {
        if (rawArmorList == null || index >= rawArmorList.size()) {
            return new ItemStack(Material.AIR);
        }

        ItemStack item = toItemStack(rawArmorList.get(index));
        return item != null ? item : new ItemStack(Material.AIR);
    }

    private ItemStack toItemStack(SerializedItemData item) {
        return item == null ? null : item.toItemStack();
    }



    // ---------------------
    // Replay-specific methods
    // ---------------------

    public void updateSneak(boolean sneaking) {
        if (this.sneaking == sneaking) return;
        this.sneaking = sneaking;

        if (sneaking) {
            metadataFlags |= 0x02; // sneaking bit
        } else {
            metadataFlags &= ~0x02;
        }

        EntityData<Byte> flagsData = new EntityData<>(0, EntityDataTypes.BYTE, metadataFlags);
        EntityData<EntityPose> poseData = new EntityData<>(6, EntityDataTypes.ENTITY_POSE, sneaking ? EntityPose.CROUCHING : EntityPose.STANDING);

        WrapperPlayServerEntityMetadata metadata = new WrapperPlayServerEntityMetadata(
                fakeEntityId,
                Arrays.asList(flagsData, poseData)
        );

        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, metadata);
    }

    public void updateSprint(boolean sprinting) {
        if (this.sprinting == sprinting) return;
        this.sprinting = sprinting;

        if (sprinting) {
            metadataFlags |= 0x08; // sprint bit
        } else {
            metadataFlags &= ~0x08;
        }

        EntityData<Byte> flagsData = new EntityData<>(0, EntityDataTypes.BYTE, metadataFlags);
        WrapperPlayServerEntityMetadata metadata =
                new WrapperPlayServerEntityMetadata(fakeEntityId, Collections.singletonList(flagsData));

        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, metadata);
    }

    public void playAttackAnimation() {
        WrapperPlayServerEntityAnimation anim = new WrapperPlayServerEntityAnimation(fakeEntityId, WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM);
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, anim);
    }

    public void showBlockPlace() {
        WrapperPlayServerEntityAnimation anim = new WrapperPlayServerEntityAnimation(fakeEntityId, WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM);
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, anim);
    }

    public void showBlockBreak(int x, int y, int z, int stage) {
        WrapperPlayServerBlockBreakAnimation breakAnim =
                new WrapperPlayServerBlockBreakAnimation(fakeEntityId, new Vector3i(x, y, z), (byte) stage);

        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, breakAnim);
    }

    public void playSwing(String hand) {
        WrapperPlayServerEntityAnimation.EntityAnimationType anim;
        if ("OFF_HAND".equalsIgnoreCase(hand)) {
            anim = WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_OFF_HAND;
        } else {
            anim = WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM;
        }

        WrapperPlayServerEntityAnimation swing =
                new WrapperPlayServerEntityAnimation(fakeEntityId, anim);
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, swing);

    }

    private boolean areItemsEqual(ItemStack a, ItemStack b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a.getType() != b.getType()) return false;
        if (a.getAmount() != b.getAmount()) return false;

        ItemMeta metaA = a.getItemMeta();
        ItemMeta metaB = b.getItemMeta();

        if (metaA == null && metaB == null) return true;
        if (metaA == null || metaB == null) return false;

        if (!Objects.equals(metaA.displayName(), metaB.displayName())) return false;
        if (!Objects.equals(metaA.lore(), metaB.lore())) return false;

        return true;
    }

    public void openInventoryForViewer(Player viewer) {
        Inventory inv = Bukkit.createInventory(null, 45, Component.text(name + "'s Inventory"));

        if (currentStorage != null) {
            List<SerializedItemData> contents = currentStorage.storage();
            if (contents != null) {
                for (int i = 0; i < contents.size() && i < 36; i++) {
                    inv.setItem(i, toItemStack(contents.get(i)));
                }
            }
        }

        if (currentEquipment != null) {
            List<SerializedItemData> armor = currentEquipment.armor();
            if (armor != null && armor.size() == 4) {
                inv.setItem(39, toItemStack(armor.get(3))); // helmet
                inv.setItem(38, toItemStack(armor.get(2))); // chestplate
                inv.setItem(37, toItemStack(armor.get(1))); // leggings
                inv.setItem(36, toItemStack(armor.get(0))); // boots
            }

            inv.setItem(40, toItemStack(currentEquipment.offHand()));
        }

        Replay.getInstance().getFoliaLib().getScheduler().runAtEntity(viewer, task -> {
            viewer.openInventory(inv);
        });
    }


}

