package com.willfp.ecoarmor.sets

import com.willfp.ecoarmor.api.event.PlayerArmorSetEquipEvent
import com.willfp.ecoarmor.api.event.PlayerArmorSetUnequipEvent
import com.willfp.ecoarmor.plugin
import com.willfp.ecoarmor.sets.ArmorSlot.Companion.getSlot
import com.willfp.ecoarmor.upgrades.Tier
import com.willfp.ecoarmor.upgrades.Tiers
import com.willfp.libreforge.Holder
import com.willfp.libreforge.ProvidedHolder
import com.willfp.libreforge.SimpleProvidedHolder
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeModifier
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.EquipmentSlotGroup
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataType
import java.lang.ref.WeakReference
import java.util.*
import java.util.concurrent.ConcurrentHashMap

object ArmorUtils {

    // Only a join (or enable with existing players) admits a session. A holder
    // query from a later quit listener must be read-only even while isOnline is true.
    private class Session(val owner: WeakReference<Player>) {
        // Only the player's entity thread mutates these fields.
        var notified: Worn? = null
        var pending = false
    }

    private class Worn(val id: String, val advanced: Boolean, var required: Int)

    private val setCache = ConcurrentHashMap<UUID, Session>()

    internal fun openSession(player: Player) {
        setCache.compute(player.uniqueId) { _, old ->
            old?.takeIf { it.owner.get() === player } ?: Session(WeakReference(player))
        }
    }

    internal fun closeSession(player: Player) {
        val session = setCache[player.uniqueId] ?: return
        if (session.owner.get() === player) setCache.remove(player.uniqueId, session)
    }

    internal fun closeSessions() = setCache.clear()

    /** Reset notification history without ending the player's session. */
    @JvmStatic
    fun removeFromCache(player: Player) {
        setCache.computeIfPresent(player.uniqueId) { _, old ->
            if (old.owner.get() === player) Session(old.owner) else old
        }
    }

    @JvmStatic
    fun clearCache() {
        setCache.replaceAll { _, old -> Session(old.owner) }
    }

    /**
     * Get armor set on an item.
     *
     * @param itemStack The itemStack to check.
     * @return The set, or null if no set is found.
     */
    @JvmStatic
    fun getSetOnItem(itemStack: ItemStack): ArmorSet? {
        // Read only the marker; constructing ItemMeta copies unrelated item data.
        val container = itemStack.persistentDataContainer
        if (container.isEmpty) return null
        val setName = container.get(
            plugin.setKey,
            PersistentDataType.STRING
        ) ?: return null
        return ArmorSets.getByID(setName)
    }

    /**
     * Get armor set on an item.
     *
     * @param meta The itemStack to check.
     * @return The set, or null if no set is found.
     */
    @JvmStatic
    fun getSetOnItem(meta: ItemMeta): ArmorSet? {
        val container = meta.persistentDataContainer
        val setName = container.get(
            plugin.setKey,
            PersistentDataType.STRING
        )
            ?: return null
        return ArmorSets.getByID(setName)
    }


    /**
     * Get active holder for an entity.
     *
     * @param entity The entity to check.
     * @return The holder, or null if not found.
     */
    @JvmStatic
    fun getActiveSet(entity: LivingEntity): Holder? {
        val armorSet = getSetOnEntity(entity)
        val advanced = isWearingAdvanced(entity)
        return if (armorSet != null) {
            if (advanced) armorSet.advancedHolder else armorSet.regularHolder
        } else {
            null
        }
    }


    /**
     * Get all active armor holders for an entity.
     *
     * @param entity The player.
     * @return The holders.
     */
    fun getActiveHolders(entity: LivingEntity): Collection<ProvidedHolder> {
        val holders = mutableListOf<ProvidedHolder>()

        val equipment = entity.equipment?.let { ArmorEquipment.read(entity, it) } ?: emptyList()

        // Pre-compute set lookups once for all items to avoid repeated PDC reads
        var itemSets: MutableList<ArmorSet?>? = null
        for (i in equipment.indices) {
            val item = equipment[i] ?: continue
            val itemSet = getSetOnItem(item) ?: continue
            if (itemSets == null) itemSets = MutableList(equipment.size) { null }
            itemSets[i] = itemSet
        }

        val partialSetsWorn = countPartialSets(itemSets ?: emptyList())
        val fullSet = if (partialSetsWorn.isEmpty()) null else findFullSet(partialSetsWorn)
        val advanced = isWearingAdvanced(equipment, fullSet, itemSets ?: emptyList())

        val set = if (fullSet != null) {
            if (advanced) fullSet.advancedHolder else fullSet.regularHolder
        } else {
            null
        }

        if (set != null) {
            holders.add(SimpleProvidedHolder(set))
        }

        for ((partialSet, count) in partialSetsWorn) {
            val suppressedByFull = fullSet != null && partialSet == fullSet && partialSet.fullSetDisablesPartialSet
            if (suppressedByFull) continue

            if (partialSet.partialHolders.isNotEmpty()) {
                if (partialSet.stackedPartialSets) {
                    for (requiredCount in partialSet.partialHolders.keys) {
                        if (count >= requiredCount) {
                            val holder = partialSet.partialHolders[requiredCount]
                            if (holder != null) holders.add(SimpleProvidedHolder(holder))
                        }
                    }
                } else {
                    val highestApplicableCount = partialSet.partialHolders.keys.filter { it <= count }.maxOrNull()
                    if (highestApplicableCount != null) {
                        val holder = partialSet.partialHolders[highestApplicableCount]
                        if (holder != null) holders.add(SimpleProvidedHolder(holder))
                    }
                }
            }
        }

        if (itemSets != null) {
            for (i in equipment.indices) {
                val itemStack = equipment[i] ?: continue
                val itemSet = itemSets[i] ?: continue
                val holder = itemSet.getSpecificHolder(itemStack) ?: continue
                holders.add(holder)
            }
        }

        if (entity is Player) {
            observe(entity, equipment, fullSet, advanced)
        }

        return holders
    }

    // A removed definition cannot supply an unequip event. Preserve the last
    // notification only while its required marked pieces are still worn.
    private fun unchanged(old: Worn?, items: List<ItemStack?>, set: ArmorSet?, advanced: Boolean): Boolean {
        if (old == null) return set == null
        if (set != null) {
            if (set.id != old.id || advanced != old.advanced) return false
            old.required = set.setRequirements
            return true
        }
        if (ArmorSets.getByID(old.id) != null) return false
        var count = 0
        for (item in items) {
            if (item?.persistentDataContainer?.get(plugin.setKey, PersistentDataType.STRING) == old.id &&
                ++count >= old.required) return true
        }
        return false
    }

    private fun observe(player: Player, items: List<ItemStack?>, set: ArmorSet?, advanced: Boolean) {
        val session = setCache[player.uniqueId] ?: return
        if (session.owner.get() !== player || session.pending ||
            unchanged(session.notified, items, set, advanced)) return

        // One owner callback per burst. Never commit intermediate scans.
        session.pending = true
        val task = player.scheduler.run(plugin, {
            session.pending = false
            if (isCurrent(player, session)) dispatch(player, session)
        }, null)
        if (task == null) session.pending = false
    }

    private fun isCurrent(player: Player, session: Session): Boolean =
        plugin.isEnabled && player.isOnline && setCache[player.uniqueId] === session

    private fun dispatch(player: Player, session: Session) {
        val items = player.inventory.armorContents.asList()
        var current = getSetOn(items)
        var advanced = isWearingAdvanced(items, current, emptyList())
        val old = session.notified
        if (unchanged(old, items, current, advanced)) return

        // Commit each event immediately before dispatch so reentrant queries
        // see the event actually being delivered, never an anticipated equip.
        session.notified = null
        val previous = old?.let { ArmorSets.getByID(it.id) }
        if (previous != null) {
            plugin.server.pluginManager.callEvent(PlayerArmorSetUnequipEvent(player, previous, old.advanced))
            if (!isCurrent(player, session)) return
            // An unequip listener may have replaced or removed the target.
            val latest = player.inventory.armorContents.asList()
            current = getSetOn(latest)
            advanced = isWearingAdvanced(latest, current, emptyList())
        }
        if (current != null) {
            session.notified = Worn(current.id, advanced, current.setRequirements)
            plugin.server.pluginManager.callEvent(PlayerArmorSetEquipEvent(player, current, advanced))
        }
    }

    /**
     * Get armor set that entity is wearing.
     *
     * @param entity The entity to check.
     * @return The set, or null if no full set is worn.
     */
    @JvmStatic
    fun getSetOnEntity(entity: LivingEntity): ArmorSet? {
        val equipment = entity.equipment?.armorContents?.toList() ?: return null
        return getSetOn(equipment)
    }

    /**
     * Get armor set that player is wearing.
     *
     * @param items The items to check.
     * @return The set, or null if no full set is worn.
     */
    @JvmStatic
    fun getSetOn(items: List<ItemStack?>): ArmorSet? {
        val found: MutableList<ArmorSet> = ArrayList()
        for (itemStack in items) {
            if (itemStack == null) {
                continue
            }
            val set = getSetOnItem(itemStack) ?: continue
            found.add(set)
        }
        return findFullSet(found)
    }

    private fun findFullSet(found: List<ArmorSet>): ArmorSet? {
        if (found.isEmpty()) return null
        val grouped = found.groupingBy { it }.eachCount()
        return findFullSet(grouped)
    }

    private fun findFullSet(grouped: Map<ArmorSet, Int>): ArmorSet? {
        for ((set, count) in grouped) {
            if (count >= set.setRequirements) {
                return set
            }
        }
        return null
    }

    /**
     * Get all armor sets that player is wearing a partial set of, paired with the amount they are wearing.
     *
     * @param items The items to check.
     * @return A map of sets to their worn amount.
     */
    @JvmStatic
    fun getPartialSetsOn(items: List<ItemStack?>): Map<ArmorSet, Int> {
        val found = mutableListOf<ArmorSet>()
        for (itemStack in items) {
            if (itemStack == null) continue
            val set = getSetOnItem(itemStack) ?: continue
            found.add(set)
        }
        if (found.isEmpty()) return emptyMap()
        return found.groupingBy { it }.eachCount()
    }

    /**
     * Get partial sets from pre-computed per-item set lookups.
     */
    private fun countPartialSets(itemSets: List<ArmorSet?>): Map<ArmorSet, Int> {
        if (itemSets.isEmpty()) return emptyMap()
        val counts = LinkedHashMap<ArmorSet, Int>()
        for (set in itemSets) {
            if (set != null) counts[set] = (counts[set] ?: 0) + 1
        }
        return counts
    }

    /**
     * Get tier on upgrade crystal.
     *
     * @param itemStack The item to check.
     * @return The found tier, or null.
     */
    @JvmStatic
    fun getCrystalTier(itemStack: ItemStack): Tier? {
        val container = itemStack.persistentDataContainer
        val key = plugin.upgradeCrystalKey
        if (!container.has(key, PersistentDataType.STRING)) return null
        return Tiers.getByID(container.get(key, PersistentDataType.STRING))
    }

    /**
     * Get tier on upgrade crystal.
     *
     * @param meta The item to check.
     * @return The found tier, or null.
     */
    @JvmStatic
    fun getCrystalTier(meta: ItemMeta): Tier? {
        return if (meta.persistentDataContainer.has(
                plugin.upgradeCrystalKey, PersistentDataType.STRING
            )
        ) {
            Tiers.getByID(
                meta.persistentDataContainer.get(
                    plugin.upgradeCrystalKey, PersistentDataType.STRING
                )
            )
        } else null
    }

    /**
     * Get tier on item.
     *
     * @param itemStack The item to check.
     * @return The found tier, or null if not found.
     */
    @JvmStatic
    fun getTier(itemStack: ItemStack): Tier? {
        val meta = itemStack.itemMeta ?: return null
        val tier = getTier(meta)
        return if (getSetOnItem(meta) != null && tier == null) {
            setTier(itemStack, Tiers.defaultTier)
            Tiers.defaultTier
        } else {
            tier
        }
    }

    /**
     * Get tier on item.
     *
     * @param meta The item to check.
     * @return The found tier, or null if not found.
     */
    @JvmStatic
    fun getTier(meta: ItemMeta): Tier? {
        if (getSetOnItem(meta) == null) {
            return null
        }
        return if (meta.persistentDataContainer.has(
                plugin.tierKey, PersistentDataType.STRING
            )
        ) {
            Tiers.getByID(
                meta.persistentDataContainer.get(
                    plugin.tierKey, PersistentDataType.STRING
                )
            )
        } else null
    }

    /**
     * Set tier on item.
     *
     * @param itemStack The item to check.
     * @param tier      The tier to set.
     */
    @JvmStatic
    fun setTier(
        itemStack: ItemStack,
        tier: Tier
    ) {
        val meta = itemStack.itemMeta ?: return
        setTierKey(meta, tier)
        val slot = getSlot(itemStack) ?: return

        val props = tier.properties[slot] ?: return

        meta.removeAttributeModifier(Attribute.ARMOR)
        meta.removeAttributeModifier(Attribute.ARMOR_TOUGHNESS)
        meta.removeAttributeModifier(Attribute.KNOCKBACK_RESISTANCE)
        meta.removeAttributeModifier(Attribute.MOVEMENT_SPEED)
        meta.removeAttributeModifier(Attribute.ATTACK_SPEED)
        meta.removeAttributeModifier(Attribute.ATTACK_DAMAGE)
        meta.removeAttributeModifier(Attribute.ATTACK_KNOCKBACK)
        meta.removeAttributeModifier(Attribute.MAX_HEALTH)
        meta.removeAttributeModifier(Attribute.JUMP_STRENGTH)
        meta.removeAttributeModifier(Attribute.GRAVITY)
        meta.removeAttributeModifier(Attribute.BURNING_TIME)
        meta.removeAttributeModifier(Attribute.EXPLOSION_KNOCKBACK_RESISTANCE)
        meta.removeAttributeModifier(Attribute.OXYGEN_BONUS)
        meta.removeAttributeModifier(Attribute.MOVEMENT_EFFICIENCY)
        meta.removeAttributeModifier(Attribute.SAFE_FALL_DISTANCE)
        meta.removeAttributeModifier(Attribute.ENTITY_INTERACTION_RANGE)
        meta.removeAttributeModifier(Attribute.BLOCK_INTERACTION_RANGE)

        val slotGroup = when (slot.slot) {
            org.bukkit.inventory.EquipmentSlot.HEAD -> EquipmentSlotGroup.HEAD
            org.bukkit.inventory.EquipmentSlot.CHEST -> EquipmentSlotGroup.CHEST
            org.bukkit.inventory.EquipmentSlot.LEGS -> EquipmentSlotGroup.LEGS
            org.bukkit.inventory.EquipmentSlot.FEET -> EquipmentSlotGroup.FEET
            else -> EquipmentSlotGroup.ANY
        }

        val slotSuffix = slot.name.lowercase(Locale.getDefault())

        fun addModifier(
            attr: Attribute,
            value: Int?,
            op: AttributeModifier.Operation,
            keySuffix: String = "",
            scaler: (Int) -> Double = { it.toDouble() }
        ) {
            value?.takeIf { it != 0 }?.let { v ->
                val keyName = "${attr.key.key}.${slotSuffix}${keySuffix}"
                meta.addAttributeModifier(
                    attr,
                    AttributeModifier(
                        NamespacedKey("ecoarmor", keyName),
                        scaler(v),
                        op,
                        slotGroup
                    )
                )
            }
        }

        addModifier(Attribute.ARMOR, props.armor, AttributeModifier.Operation.ADD_NUMBER)
        addModifier(Attribute.ARMOR_TOUGHNESS, props.toughness, AttributeModifier.Operation.ADD_NUMBER)
        addModifier(Attribute.MAX_HEALTH, props.maxHealth, AttributeModifier.Operation.ADD_NUMBER)
        addModifier(Attribute.ATTACK_DAMAGE, props.attackDamageFlat, AttributeModifier.Operation.ADD_NUMBER, ".flat")
        addModifier(Attribute.ATTACK_SPEED, props.attackSpeedFlat, AttributeModifier.Operation.ADD_NUMBER, ".flat")
        addModifier(Attribute.SAFE_FALL_DISTANCE, props.safeFallDistance, AttributeModifier.Operation.ADD_NUMBER)
        addModifier(Attribute.OXYGEN_BONUS, props.oxygenBonus, AttributeModifier.Operation.ADD_NUMBER)

        val pctScaler: (Int) -> Double = { it / 100.0 }
        addModifier(Attribute.MOVEMENT_SPEED, props.speedPercentage, AttributeModifier.Operation.ADD_SCALAR, ".pct", pctScaler)
        addModifier(Attribute.ATTACK_SPEED, props.attackSpeedPercentage, AttributeModifier.Operation.ADD_SCALAR, ".pct", pctScaler)
        addModifier(Attribute.ATTACK_DAMAGE, props.attackDamagePercentage, AttributeModifier.Operation.ADD_SCALAR, ".pct", pctScaler)
        addModifier(Attribute.ATTACK_KNOCKBACK, props.attackKnockbackPercentage, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)
        addModifier(Attribute.JUMP_STRENGTH, props.jumpStrength, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)
        addModifier(Attribute.GRAVITY, props.gravityPercentage, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)
        addModifier(Attribute.BURNING_TIME, props.burningTimePercentage, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)
        addModifier(Attribute.MOVEMENT_EFFICIENCY, props.movementEfficiency, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)
        addModifier(Attribute.ENTITY_INTERACTION_RANGE, props.entityInteractionRangePercentage, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)
        addModifier(Attribute.BLOCK_INTERACTION_RANGE, props.blockInteractionRangePercentage, AttributeModifier.Operation.ADD_SCALAR, "", pctScaler)

        val fracScaler: (Int) -> Double = { it / 100.0 }
        addModifier(Attribute.KNOCKBACK_RESISTANCE, props.knockbackResistance, AttributeModifier.Operation.ADD_NUMBER, "", fracScaler)
        addModifier(Attribute.EXPLOSION_KNOCKBACK_RESISTANCE, props.explosionKnockbackResistance, AttributeModifier.Operation.ADD_NUMBER, "", fracScaler)

        itemStack.itemMeta = meta
    }

    /**
     * Set tier on item.
     *
     * @param meta The item to check.
     * @param tier      The tier to set.
     */
    @JvmStatic
    fun setTierKey(
        meta: ItemMeta,
        tier: Tier
    ) {
        if (!meta.persistentDataContainer.has(
                plugin.setKey,
                PersistentDataType.STRING
            )
        ) {
            return
        }
        meta.persistentDataContainer.set(
            plugin.tierKey,
            PersistentDataType.STRING,
            tier.id
        )
    }


    /**
     * Get if entity is wearing advanced set.
     *
     * @param entity The entity to check.
     * @return If advanced.
     */
    @JvmStatic
    fun isWearingAdvanced(entity: LivingEntity): Boolean {
        val equipment = entity.equipment?.armorContents?.toList() ?: return false
        return isWearingAdvanced(equipment)
    }

    /**
     * Get if player is wearing advanced set.
     *
     * @param items The items to check.
     * @return If advanced.
     */
    @JvmStatic
    fun isWearingAdvanced(items: List<ItemStack?>): Boolean {
        if (getSetOn(items) == null) {
            return false
        }
        for (itemStack in items) {
            if (itemStack == null) {
                return false
            }
            if (!isAdvanced(itemStack)) {
                return false
            }
        }
        return true
    }

    /**
     * Check advanced status using pre-computed full set and item list (avoids redundant PDC reads).
     */
    private fun isWearingAdvanced(items: List<ItemStack?>, fullSet: ArmorSet?, itemSets: List<ArmorSet?>): Boolean {
        if (fullSet == null) return false
        for (itemStack in items) {
            if (itemStack == null) return false
            if (!isAdvanced(itemStack)) return false
        }
        return true
    }

    /**
     * Get if item is advanced.
     *
     * @param itemStack The item to check.
     * @return If advanced.
     */
    @JvmStatic
    fun isAdvanced(itemStack: ItemStack): Boolean {
        val container = itemStack.persistentDataContainer
        val key = plugin.advancedKey
        return container.has(key, PersistentDataType.INTEGER) &&
            container.get(key, PersistentDataType.INTEGER) == 1
    }

    /**
     * Get if item is advanced.
     *
     * @param meta The item to check.
     * @return If advanced.
     */
    @JvmStatic
    fun isAdvanced(meta: ItemMeta): Boolean {
        return if (meta.persistentDataContainer.has(
                plugin.advancedKey,
                PersistentDataType.INTEGER
            )
        ) {
            meta.persistentDataContainer.get(
                plugin.advancedKey,
                PersistentDataType.INTEGER
            ) == 1
        } else false
    }

    /**
     * Set if item is advanced.
     *
     * @param itemStack The item to set.
     * @param advanced  If the item should be advanced.
     */
    @JvmStatic
    fun setAdvanced(
        itemStack: ItemStack,
        advanced: Boolean
    ) {
        val meta = itemStack.itemMeta ?: return
        meta.persistentDataContainer.set(
            plugin.advancedKey,
            PersistentDataType.INTEGER,
            if (advanced) 1 else 0
        )
        itemStack.itemMeta = meta
    }

    /**
     * Get the set from a shard.
     *
     * @param itemStack The item to check.
     * @return The set, or null if not a shard.
     */
    @JvmStatic
    fun getShardSet(itemStack: ItemStack): ArmorSet? {
        val meta = itemStack.itemMeta ?: return null
        return getShardSet(meta)
    }

    /**
     * Get the set from a shard.
     *
     * @param meta The item to check.
     * @return The set, or null if not a shard.
     */
    @JvmStatic
    fun getShardSet(meta: ItemMeta): ArmorSet? {
        val shardSet = meta.persistentDataContainer.get(
            plugin.advancementShardKey, PersistentDataType.STRING
        )
            ?: return null
        return ArmorSets.getByID(shardSet)
    }
}

val Holder.armorSet: ArmorSet?
    get() = ArmorSets.getByID(this.id.key.removeSuffix("_advanced"))
