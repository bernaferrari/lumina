package com.lumina.ui.viewmodel.home

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.VncMachine
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_enter_a_9_digit_lumina_id
import com.lumina.ui.res.msg_enter_an_ip_address_or_hostname
import com.lumina.ui.res.msg_enter_the_device_password
import com.lumina.ui.res.msg_removed_from_address_book
import com.lumina.ui.res.msg_renamed_to
import com.lumina.ui.res.msg_saved
import com.lumina.ui.res.msg_something_went_wrong_try_again
import com.lumina.ui.res.msg_updated
import com.lumina.ui.text.computerDisplayName
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeState
import kotlinx.coroutines.CancellationException
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/** Saved-host, manual-address, and legacy machine connection actions. */
internal class HomeSavedHostActions(
    private val container: OrbitContainerHost<HomeState, HomeState, HomeSideEffect>,
    private val discovery: HomeDiscoveryDeps,
    private val settings: HomeSettingsDeps,
    private val homeConnect: HomeConnectCoordinator,
    private val machines: HomeMachinesCoordinator,
    private val discoverHosts: (showErrors: Boolean) -> Unit,
    private val connectToHost: (hostId: String, displayNameOverride: String?) -> Unit,
    private val launchSession: suspend Syntax<HomeState, HomeSideEffect>.(String) -> Unit,
    private val saveRelayRoute: suspend Syntax<HomeState, HomeSideEffect>.(String, String, String) -> String?,
) {
    fun setSavedHostTransport(hostId: String, preference: TransportPreference) = container.intent {
        val host =
            discovery.hostRepository.getHost(hostId)
                ?: state.savedHosts.find { it.id == hostId }
                ?: state.hosts.find { it.id == hostId }
        val displayName = host?.displayName ?: hostId
        homeConnect.setSavedHostTransport(hostId, preference, displayName)
        reduce { state.copy(transportOverrides = state.transportOverrides + (hostId to preference)) }
        postSideEffect(HomeSideEffect.ShowMessage(homeConnect.transportSavedMessage(preference)))
    }

    fun renameSavedHost(hostId: String, displayName: String) = container.intent {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return@intent
        homeConnect.renameSavedHost(hostId, trimmed)
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_renamed_to, computerDisplayName(trimmed))))
        discoverHosts(false)
    }

    fun addSavedHost(hostId: String, displayName: String, platform: Platform, notes: String, colorHex: String?) = container.intent {
        val trimmedId = hostId.trim()
        val trimmedName = displayName.trim().ifEmpty { trimmedId }
        if (trimmedId.isEmpty()) return@intent
        settings.interactionLogger.action("screen.address_book", "address_book.add", mapOf("host_id" to trimmedId))
        val existing = state.addressBook.find { it.hostId == trimmedId }
        discovery.savedHostRepository.upsert(
            SavedHost(
                id = existing?.id ?: trimmedId,
                hostId = trimmedId,
                displayName = trimmedName,
                platform = platform,
                lastConnected = existing?.lastConnected,
                notes = notes.trim(),
                colorHex = colorHex,
                iconEmoji = existing?.iconEmoji,
            ),
        )
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, computerDisplayName(trimmedName))))
    }

    /**
     * Saved computers' Add: keep a computer the Add flow found (nearby, or just paired) in
     * the address book without connecting to it. Its notes, color and icon survive a re-add.
     */
    fun saveComputer(hostId: String) = container.intent {
        val host = (state.nearbyHosts + state.hosts + state.savedHosts).find { it.id == hostId }
            ?: discovery.hostRepository.getHost(hostId)
        host?.let { discovery.hostRepository.upsertHost(it) }
        upsertAddressBookEntry(hostId, host?.displayName?.takeIf { it.isNotBlank() } ?: hostId, host?.platform)
    }

    /** Saved computers' Add, from "ID or address": the address is kept as typed, not connected to. */
    fun saveAddress(address: String) = container.intent {
        val trimmed = homeConnect.validateManualAddress(address)
        if (trimmed == null) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_an_ip_address_or_hostname)))
            return@intent
        }
        upsertAddressBookEntry(trimmed, computerDisplayName(trimmed), null)
    }

    /** Saved computers' Add, from a Lumina ID: its password is stored the way connecting stores it. */
    fun saveRelayDevice(deviceId: String, password: String) = container.intent {
        val trimmedId = homeConnect.validateRelayDeviceId(deviceId)
        val trimmedPassword = password.trim()
        if (trimmedId == null || trimmedPassword.isEmpty()) {
            val message = if (trimmedId == null) Res.string.msg_enter_a_9_digit_lumina_id else Res.string.msg_enter_the_device_password
            postSideEffect(HomeSideEffect.ShowMessage(uiText(message)))
            return@intent
        }
        val displayName = (state.hosts + state.savedHosts).find { it.id == trimmedId }?.displayName ?: trimmedId
        val hostId = saveRelayRoute(trimmedId, trimmedPassword, displayName) ?: return@intent
        upsertAddressBookEntry(hostId, displayName, null)
    }

    private suspend fun Syntax<HomeState, HomeSideEffect>.upsertAddressBookEntry(
        hostId: String,
        displayName: String,
        platform: Platform?,
    ) {
        settings.interactionLogger.action("screen.address_book", "address_book.add", mapOf("host_id" to hostId))
        val existing = state.addressBook.find { it.hostId == hostId }
        val name = existing?.displayName?.takeIf { it.isNotBlank() && it != hostId } ?: displayName
        discovery.savedHostRepository.upsert(
            SavedHost(
                id = existing?.id ?: hostId,
                hostId = hostId,
                displayName = name,
                platform = platform ?: existing?.platform ?: Platform.WEB,
                lastConnected = existing?.lastConnected,
                notes = existing?.notes.orEmpty(),
                colorHex = existing?.colorHex,
                iconEmoji = existing?.iconEmoji,
            ),
        )
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, computerDisplayName(name))))
    }

    /** Edit an existing address-book entry (notes / color / display name / platform). */
    fun updateSavedHost(host: SavedHost) = container.intent {
        settings.interactionLogger.action("screen.address_book", "address_book.update", mapOf("host_id" to host.hostId))
        discovery.savedHostRepository.upsert(host)
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_updated, computerDisplayName(host.displayName))))
    }

    fun removeFromAddressBook(id: String) = container.intent {
        settings.interactionLogger.action("screen.address_book", "address_book.delete", mapOf("id" to id))
        discovery.savedHostRepository.delete(id)
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_removed_from_address_book)))
    }

    /** Connect straight from an address-book entry, refreshing [SavedHost.lastConnected]. */
    fun connectToSavedHost(host: SavedHost) = container.intent {
        connectToHost(
            host.hostId,
            host.displayName,
        )
    }

    fun connectToAddress(address: String) = container.intent {
        val trimmed = homeConnect.validateManualAddress(address)
        if (trimmed == null) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_an_ip_address_or_hostname)))
            return@intent
        }
        settings.interactionLogger.action("screen.home", "host.connect_manual", mapOf("address" to trimmed))
        launchSession(trimmed)
    }

    fun connectToVncMachine(machine: VncMachine) = container.intent {
        settings.interactionLogger.action(
            "screen.home",
            "vnc.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        launchSession(machine.id)
    }

    suspend fun saveRdpMachine(machine: RdpMachine, password: String? = null) = machines.saveRdpMachine(machine, password)

    fun saveGliffComputer(gliff: com.lumina.domain.model.GliffProfile, password: String, connect: Boolean) = container.intent {
        try {
            val id = homeConnect.saveGliffComputer(gliff, password)
            if (connect) {
                reduce { state.copy(connectionStatus = ConnectionStatus.CONNECTING) }
                postSideEffect(HomeSideEffect.NavigateToSession(id))
            } else {
                discoverHosts(false)
                postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, gliff.host)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            postSideEffect(
                HomeSideEffect.ShowMessage(
                    error.message?.let(::verbatim) ?: uiText(Res.string.msg_something_went_wrong_try_again),
                ),
            )
        }
    }

    fun wakeVncMachine(machine: VncMachine) = container.intent {
        postSideEffect(
            HomeSideEffect.ShowMessage(
                homeConnect.wakeMessage(machine.name, machine.wakeMacAddress, machine.host),
            ),
        )
    }

    fun wakeRdpMachine(machine: RdpMachine) = container.intent {
        postSideEffect(
            HomeSideEffect.ShowMessage(
                homeConnect.wakeMessage(machine.name, machine.wakeMacAddress, machine.host),
            ),
        )
    }

    fun connectToRdpMachine(machine: RdpMachine) = container.intent {
        settings.interactionLogger.action(
            "screen.home",
            "rdp.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        launchSession(machine.id)
    }
}
