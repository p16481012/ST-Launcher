package app.tavernbridge.launcher.identity

import org.junit.Assert.*
import org.junit.Test

class IdentitySwitchPolicyTest {
    private val aliases = AppIdentity.entries.flatMap { listOf(IdentityAlias(it, false), IdentityAlias(it, true)) }
    private fun stateOf(identity: AppIdentity) = aliases.associateWith { it.identity == identity }

    @Test fun unchangedAndUpgradedInstallsUseManifestDefaultWithoutOverrides() {
        val untouched = aliases.associateWith { it.manifestEnabled }
        assertEquals(AppIdentity.DEFAULT, chooseIdentity(untouched))
        assertTrue(aliasChanges(untouched, AppIdentity.DEFAULT).isEmpty())
    }

    @Test fun legacySwitchAlwaysKeepsAHomeAndShareTargetEvenWhenInterrupted() {
        for (before in AppIdentity.entries) for (after in AppIdentity.entries) {
            val visible = stateOf(before).toMutableMap()
            for (alias in aliasChanges(visible, after)) {
                visible[alias] = alias.identity == after
                assertTrue(visible.any { (entry, active) -> !entry.share && active })
                assertTrue(visible.any { (entry, active) -> entry.share && active })
                val recovered = visible.toMutableMap()
                val best = chooseIdentity(recovered)
                aliasChanges(recovered, best).forEach { recovered[it] = it.identity == best }
                assertEquals(stateOf(best), recovered)
            }
            assertEquals(stateOf(after), visible)
        }
    }

    @Test fun inconsistentOverridesPreferACompleteDiscreetPairAndRecoverMissingDefaults() {
        assertEquals(AppIdentity.DEFAULT, chooseIdentity(aliases.associateWith { false }))
        val mixed = stateOf(AppIdentity.DEFAULT).toMutableMap()
        mixed[IdentityAlias(AppIdentity.CALENDAR, false)] = true
        assertEquals(AppIdentity.DEFAULT, chooseIdentity(mixed))
        mixed[IdentityAlias(AppIdentity.CALENDAR, true)] = true
        assertEquals(AppIdentity.CALENDAR, chooseIdentity(mixed))
        val shareOnly = aliases.associateWith { it == IdentityAlias(AppIdentity.MEMO, true) }
        assertEquals(AppIdentity.MEMO, chooseIdentity(shareOnly))
    }
}
