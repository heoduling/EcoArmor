package com.willfp.ecoarmor.sets

import com.google.common.collect.ImmutableList
import com.willfp.eco.core.config.interfaces.Config
import com.willfp.eco.core.registry.Registry
import com.willfp.libreforge.loader.LibreforgePlugin
import com.willfp.libreforge.loader.configs.ConfigCategory
import com.willfp.libreforge.loader.configs.LegacyLocation
import org.bukkit.NamespacedKey

object ArmorSets : ConfigCategory("set", "sets") {
    /**
     * Registered armor sets.
     */
    private val registry = Registry<ArmorSet>()

    // Only the configuration loader mutates registry. Region threads must not see
    // the empty or partially rebuilt registry between clear() and afterReload().
    private class Snapshot(val values: List<ArmorSet>) {
        val byId = values.associateBy { it.id }
        val itemKeys = values.flatMapTo(mutableSetOf()) { it.itemKeys }
    }

    @Volatile
    private var active = Snapshot(emptyList())
    private var reloading = false
    internal val itemKeys: Set<NamespacedKey>
        get() = active.itemKeys

    override val legacyLocation = LegacyLocation(
        "ecoarmor.yml",
        "sets"
    )

    /**
     * Get all registered [ArmorSet]s.
     *
     * @return A list of all [ArmorSet]s.
     */
    @JvmStatic
    fun values(): List<ArmorSet> {
        return active.values
    }

    /**
     * Get [ArmorSet] matching ID.
     *
     * @param name The name to search for.
     * @return The matching [ArmorSet], or null if not found.
     */
    @JvmStatic
    fun getByID(name: String): ArmorSet? {
        return active.byId[name]
    }

    override fun clear(plugin: LibreforgePlugin) {
        reloading = true
        registry.clear()
    }

    override fun acceptConfig(plugin: LibreforgePlugin, id: String, config: Config) {
        registry.register(ArmorSet(id, config))
        if (!reloading) publish()
    }

    override fun afterReload(plugin: LibreforgePlugin) {
        publish()
        reloading = false
    }

    private fun publish() {
        active = Snapshot(ImmutableList.copyOf(registry.values()))
    }
}
