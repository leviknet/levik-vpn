package com.leviknet.vpn.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TabNavigationTest {
    @Test
    fun `back retraces visits including a manual return to home`() {
        var state = AppUiState()
            .selectTab(AppTab.SERVERS)
            .selectTab(AppTab.STATS)
            .selectTab(AppTab.SERVERS)
            .selectTab(AppTab.HOME)

        for (expected in listOf(AppTab.SERVERS, AppTab.STATS, AppTab.SERVERS, AppTab.HOME)) {
            state = state.backToPreviousTab()
            assertEquals(expected, state.tab)
        }
        assertSame(state, state.backToPreviousTab())
    }

    @Test
    fun `reselecting a tab adds no step and switching after back discards the old route`() {
        val servers = AppUiState().selectTab(AppTab.SERVERS)
        assertSame(servers, servers.selectTab(AppTab.SERVERS))
        val profile = servers.selectTab(AppTab.STATS).backToPreviousTab().selectTab(AppTab.PROFILE)
        assertEquals(servers, profile.backToPreviousTab())
        assertEquals(AppTab.HOME, servers.backToPreviousTab().tab)
    }

    @Test
    fun `a long history still ends on home`() {
        var state = AppUiState()
        repeat(100) {
            state = state.selectTab(if (it % 2 == 0) AppTab.SERVERS else AppTab.STATS)
        }
        repeat(state.tabHistory.size) { state = state.backToPreviousTab() }
        assertEquals(AppTab.HOME, state.backToPreviousTab().tab)
    }

    @Test
    fun `returning to profile does not reopen subscription management`() {
        val profile = AppUiState().selectTab(AppTab.PROFILE)
        val plans = profile.copy(subscriptionManagementOpen = true)
        assertEquals(profile, plans.selectTab(AppTab.SERVERS).backToPreviousTab())
    }
}
