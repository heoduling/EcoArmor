package com.willfp.ecoarmor.sets

import com.willfp.ecoarmor.plugin
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity as NativeLivingEntity
import net.minecraft.world.item.ItemStack as NativeItem
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.craftbukkit.entity.CraftLivingEntity
import org.bukkit.craftbukkit.inventory.CraftEntityEquipment
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.EntityEquipment
import org.bukkit.inventory.ItemStack
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object ArmorEquipment {
    private enum class Mode { DISABLED, PENDING, CHECKING, ENABLED }
    private val mode = AtomicReference(Mode.DISABLED)

    private val warnedUnsupported = AtomicBoolean()

    fun initialize() {
        warnedUnsupported.set(false)
        mode.set(Mode.CHECKING)
        try {
            NativeArmor.checkInterfaces()
            plugin.logger.info("Empty armor optimization pending owner-region sample check")
            mode.set(Mode.PENDING)
        } catch (error: LinkageError) {
            disable(error)
        } catch (error: Exception) {
            // Interface discovery only. No live entity access here.
            disable(error)
        }
    }

    private fun disable(error: Throwable) {
        if (mode.getAndSet(Mode.DISABLED) != Mode.DISABLED) {
            plugin.logger.warning("Empty armor optimization disabled, using Bukkit snapshots ($error)")
        }
    }

    fun read(entity: LivingEntity, equipment: EntityEquipment): List<ItemStack?> {
        if (entity !is Player) {
            val state = mode.get()
            try {
                if ((state == Mode.ENABLED || state == Mode.PENDING) && NativeArmor.supports(entity, equipment)) {
                    val ready = state == Mode.ENABLED || verifyOnce(entity)
                    if (ready && NativeArmor.isEmpty(entity)) {
                        return emptyList()
                    }
                }
            } catch (error: LinkageError) {
                disable(error)
            } catch (error: UnsupportedOperationException) {
                // An optional accessor can be unavailable for one view or one read.
                if (warnedUnsupported.compareAndSet(false, true)) {
                    plugin.logger.warning("Optional armor access unsupported, using Bukkit for this read ($error)")
                }
            }
        }
        // Keep this outside the optional path: a failing Bukkit read must remain visible.
        return equipment.armorContents.asList()
    }

    private fun verifyOnce(entity: LivingEntity): Boolean {
        if (!Bukkit.isOwnedByCurrentRegion(entity) || !mode.compareAndSet(Mode.PENDING, Mode.CHECKING)) return false
        try {
            if (!NativeArmor.samplesMatch(entity)) {
                disable(IllegalArgumentException("Bukkit and native armor samples disagree"))
            } else if (mode.compareAndSet(Mode.CHECKING, Mode.ENABLED)) {
                plugin.logger.info("Empty armor optimization enabled after Bukkit sample check")
            }
        } catch (error: IllegalStateException) {
            // Folia reports ownership violations this way. Never hide them.
            disable(error)
            throw error
        } catch (error: RuntimeException) {
            disable(error)
        }
        return mode.get() == Mode.ENABLED
    }

    // Optional symbols stay in this nested class. No method lookup in the read path.
    private object NativeArmor {
        fun checkInterfaces() {
            val craft = CraftLivingEntity::class.java
            val living = NativeLivingEntity::class.java
            val item = NativeItem::class.java
            val slot = EquipmentSlot::class.java
            val loader = Bukkit.getServer().javaClass.classLoader
            require(listOf(craft, living, item, slot, CraftEntityEquipment::class.java).all {
                it.classLoader === loader
            }) { "Unexpected server class loader" }
            val lookup = MethodHandles.publicLookup()
            lookup.findVirtual(craft, "getHandle", MethodType.methodType(living))
            lookup.findVirtual(living, "getItemBySlot", MethodType.methodType(item, slot))
            lookup.findVirtual(item, "isEmpty", MethodType.methodType(java.lang.Boolean.TYPE))
            require(setOf(EquipmentSlot.FEET, EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD).size == 4)
        }

        fun supports(entity: LivingEntity, equipment: EntityEquipment): Boolean =
            equipment.javaClass == CraftEntityEquipment::class.java &&
                entity is CraftLivingEntity &&
                entity.javaClass.classLoader === CraftLivingEntity::class.java.classLoader &&
                equipment.holder === entity

        fun samplesMatch(owner: LivingEntity): Boolean {
            // createEntity does not spawn the stand. Only this detached sample is mutated.
            val world = owner.world
            val location = owner.location
            val sample = try {
                world.createEntity(location, ArmorStand::class.java)
            } catch (error: IllegalStateException) {
                // Only the detached factory is optional. Never mask lost region ownership.
                if (!Bukkit.isOwnedByCurrentRegion(owner) || !Bukkit.isOwnedByCurrentRegion(location)) throw error
                throw UnsupportedOperationException("Cannot create detached armor sample ($error)", error)
            }
            val view = sample.equipment
            if (!supports(sample, view)) return false
            val slots = arrayOf(EquipmentSlot.FEET, EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD)
            val gear = arrayOf(Material.IRON_BOOTS, Material.IRON_LEGGINGS, Material.ELYTRA, Material.CARVED_PUMPKIN)
            val handle = (sample as CraftLivingEntity).handle
            // -1 checks the initial state, slots.size checks clearing the last piece.
            for (occupied in -1..slots.size) {
                if (occupied >= 0) {
                    view.armorContents = Array(4) { if (it == occupied) ItemStack(gear[it]) else null }
                }
                val snapshot = view.armorContents
                if (snapshot.size != 4 || isEmpty(sample) != (occupied !in slots.indices)) return false
                for (i in slots.indices) {
                    val stack = snapshot[i]
                    val empty = stack == null || stack.type.isAir
                    if (empty != (i != occupied) || empty != handle.getItemBySlot(slots[i]).isEmpty) return false
                    if (i == occupied && stack?.type != gear[i]) return false
                }
            }
            return true
        }

        fun isEmpty(entity: LivingEntity): Boolean {
            // getHandle enforces Folia ownership. Test common single pieces first.
            val handle = (entity as CraftLivingEntity).handle
            return handle.getItemBySlot(EquipmentSlot.FEET).isEmpty &&
                handle.getItemBySlot(EquipmentSlot.HEAD).isEmpty &&
                handle.getItemBySlot(EquipmentSlot.LEGS).isEmpty &&
                handle.getItemBySlot(EquipmentSlot.CHEST).isEmpty
        }
    }
}
