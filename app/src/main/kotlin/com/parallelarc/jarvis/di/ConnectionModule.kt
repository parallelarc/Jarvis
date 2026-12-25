package com.parallelarc.jarvis.di

import android.content.Context
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.band.DeviceLease
import com.parallelarc.jarvis.connection.AndroidTransportFactory
import com.parallelarc.jarvis.connection.BloksRelay
import com.parallelarc.jarvis.connection.CaptureState
import com.parallelarc.jarvis.connection.DataFetcher
import com.parallelarc.jarvis.connection.InternetSwitch
import com.parallelarc.jarvis.connection.LeaseService
import com.parallelarc.jarvis.connection.LinkKind
import com.parallelarc.jarvis.connection.LocationShare
import com.parallelarc.jarvis.connection.MapsConstellation
import com.parallelarc.jarvis.connection.MapsStore
import com.parallelarc.jarvis.connection.MapsSupport
import com.parallelarc.jarvis.connection.MotionActivity
import com.parallelarc.jarvis.connection.Navigation
import com.parallelarc.jarvis.connection.Panels
import com.parallelarc.jarvis.connection.PeerAppInfo
import com.parallelarc.jarvis.connection.PhoneCalls
import com.parallelarc.jarvis.connection.PhoneInternet
import com.parallelarc.jarvis.connection.PhoneMedia
import com.parallelarc.jarvis.connection.PhoneMessages
import com.parallelarc.jarvis.connection.PhoneSensors
import com.parallelarc.jarvis.connection.PhoneSharing
import com.parallelarc.jarvis.connection.PlaceSearch
import com.parallelarc.jarvis.connection.UserLocation
import com.parallelarc.jarvis.connection.WebApps
import com.parallelarc.jarvis.core.assistant.Assistant
import com.parallelarc.jarvis.core.assistant.AssistantConfigStore
import com.parallelarc.jarvis.core.assistant.Brain
import com.parallelarc.jarvis.core.assistant.ChatGptPlan
import com.parallelarc.jarvis.core.assistant.Diary
import com.parallelarc.jarvis.core.assistant.GlassesPhotos
import com.parallelarc.jarvis.core.assistant.Hearing
import com.parallelarc.jarvis.core.assistant.SVC_ASSISTANT
import com.parallelarc.jarvis.core.assistant.SVC_GLASSES_PHOTO
import com.parallelarc.jarvis.core.assistant.SVC_HEARING
import com.parallelarc.jarvis.core.assistant.SVC_TAR
import com.parallelarc.jarvis.core.assistant.Timers
import com.parallelarc.jarvis.core.assistant.Voice
import com.parallelarc.jarvis.core.assistant.mcp.McpHub
import com.parallelarc.jarvis.core.assistant.mcp.McpStore
import com.parallelarc.jarvis.core.connection.Captions
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesWifi
import com.parallelarc.jarvis.core.connection.RealSessionHostFactory
import com.parallelarc.jarvis.core.connection.SVC_PEER_BUILD_INFO
import com.parallelarc.jarvis.core.connection.SessionHostFactory
import com.parallelarc.jarvis.core.connection.Shutter
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.connection.TransportFactory
import com.parallelarc.jarvis.core.connection.isDisplayBuild
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.core.identity.KeystoreSealer
import com.parallelarc.jarvis.core.media.AirshipReceiver
import com.parallelarc.jarvis.core.media.Albums
import com.parallelarc.jarvis.core.media.GlassesConfig
import com.parallelarc.jarvis.core.media.LiveOutputs
import com.parallelarc.jarvis.core.media.LiveSettingsStore
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.media.Screencast
import com.parallelarc.jarvis.core.media.StreamReceiver
import com.parallelarc.jarvis.core.protocol.SVC_AIRSHIP
import com.parallelarc.jarvis.core.protocol.SVC_MEDIA_STREAMING_CONTROL
import com.parallelarc.jarvis.core.protocol.ServiceId
import com.parallelarc.jarvis.core.session.DataXConnection
import com.parallelarc.jarvis.core.session.DataXMessage
import com.parallelarc.jarvis.core.session.Responder
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.RlDriveResponder
import com.parallelarc.jarvis.core.settings.SVC_RLDRIVE
import com.parallelarc.jarvis.core.settings.asBool
import com.parallelarc.jarvis.core.transport.FileWireLog
import com.parallelarc.jarvis.core.transport.LeKeeper
import com.parallelarc.jarvis.core.transport.LinkMeter
import com.parallelarc.jarvis.language.PROCESSING_TIMEOUT
import com.parallelarc.jarvis.metaai.AssistantCamera
import com.parallelarc.jarvis.notify.GlassesNotification
import com.parallelarc.jarvis.notify.NotifyIcons
import com.parallelarc.jarvis.phone.PhoneActions
import com.parallelarc.jarvis.phone.PhoneLine
import com.parallelarc.jarvis.outside.KitTools
import com.parallelarc.jarvis.outside.KitVoices
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/** Where the connection is assembled. */
@Module
@InstallIn(SingletonComponent::class)
object ConnectionModule {

    /** The sealed store, in the app's own files directory. */
    @Provides
    @Singleton
    fun identityStore(@ApplicationContext context: Context): IdentityStore =
        IdentityStore(File(context.filesDir, IdentityStore.DIRECTORY), KeystoreSealer())

    /**
     * Debug builds append every SDU to `files/wire.log`, in the desktop's format, so a phone run
     * can be diffed against a desktop run.
     */
    @Provides
    @Singleton
    fun transportFactory(@ApplicationContext context: Context, meter: LinkMeter, kind: LinkKind, keeper: LeKeeper): TransportFactory =
        AndroidTransportFactory(
            context,
            wireLog = if (BuildConfig.DEBUG) FileWireLog(File(context.filesDir, "wire.log")) else null,
            wifiMeter = meter,
            kind = kind,
            keeper = keeper,
        )

    @Provides
    @Singleton
    fun leKeeper(@ApplicationContext context: Context): LeKeeper = LeKeeper(context)

    @Provides
    @Singleton
    fun linkMeter(): LinkMeter = LinkMeter()

    @Provides
    @Singleton
    fun airship(@ApplicationContext context: Context): AirshipReceiver =
        AirshipReceiver(File(context.cacheDir, "airship"))

    @Provides
    @Singleton
    fun rlDrive(): RlDriveResponder = RlDriveResponder()

    @Provides
    @Singleton
    fun streamReceiver(): StreamReceiver = StreamReceiver()

    @Provides
    @Singleton
    fun sessionHostFactory(
        transports: TransportFactory,
        airship: AirshipReceiver,
        drive: RlDriveResponder,
        stream: StreamReceiver,
        photos: GlassesPhotos,
        timers: Timers,
        // A Provider, because these need the connection this factory feeds.
        hearing: Provider<Hearing>,
        assistant: Provider<Assistant>,
        lease: Provider<DeviceLease>,
        icons: NotifyIcons,
        internet: InternetSwitch,
        fetcher: DataFetcher,
        tunnel: PhoneInternet,
        panels: Panels,
        bloks: BloksRelay,
        location: LocationShare,
        messages: PhoneMessages,
        sharing: PhoneSharing,
        calls: PhoneCalls,
        media: PhoneMedia,
        captureState: CaptureState,
        leases: LeaseService,
        navigation: Navigation,
        placeSearch: PlaceSearch,
        mapsSupport: MapsSupport,
        mapsStore: MapsStore,
        mapsConstellation: MapsConstellation,
        webApps: WebApps,
        phoneSensors: PhoneSensors,
        userLocation: UserLocation,
        peerAppInfo: PeerAppInfo,
    ): SessionHostFactory = RealSessionHostFactory(
        transports,
        responders = mapOf(
            SVC_AIRSHIP to airship,
            SVC_RLDRIVE to drive,
            SVC_MEDIA_STREAMING_CONTROL to stream,
            SVC_ASSISTANT to later(assistant),
            SVC_GLASSES_PHOTO to photos,
            SVC_TAR to timers,
            GlassesNotification.SVC to icons,
            InternetSwitch.SVC to internet,
            InternetSwitch.PING_SVC to internet.ping,
            MotionActivity.SVC to MotionActivity,
            DataFetcher.SVC to fetcher,
            PhoneInternet.SVC to tunnel,
            Panels.SVC to panels,
            BloksRelay.SVC to bloks,
            LocationShare.SVC to location,
            PhoneMessages.SVC to messages,
            PhoneSharing.SVC to sharing,
            PhoneCalls.SVC to calls,
            PhoneMedia.SVC to media,
            CaptureState.SVC to captureState,
            LeaseService.SVC to leases,
            Navigation.SVC to navigation,
            PlaceSearch.SVC to placeSearch,
            MapsSupport.SVC to mapsSupport,
            MapsStore.SVC to mapsStore,
            MapsConstellation.SVC to mapsConstellation,
            WebApps.SVC to webApps,
            PhoneSensors.SVC to phoneSensors,
            UserLocation.SVC to userLocation,
            SVC_PEER_BUILD_INFO to peerAppInfo,
            SVC_HEARING to later(hearing),
            ServiceId.CONN_DEVICE_LEASE.value to later(lease),
        ),
    )

    /** [p]'s responder, fetched when a message comes; closes reach it too. */
    private fun later(p: Provider<out Responder>) = object : Responder {
        override suspend fun respond(message: DataXMessage, connection: DataXConnection) = p.get().respond(message, connection)
        override suspend fun closed(channelId: Int, connection: DataXConnection) = p.get().closed(channelId, connection)
    }

    @Provides
    @Singleton
    fun timers(@ApplicationContext context: Context): Timers = Timers(File(context.filesDir, "timers.json"))

    @Provides
    @Singleton
    fun hearing(connection: GlassesConnection): Hearing = Hearing(connection)

    @Provides
    @Singleton
    fun teleprompter(connection: GlassesConnection): Teleprompter = Teleprompter(connection)

    @Provides
    @Singleton
    fun captions(connection: GlassesConnection): Captions = Captions(connection)

    @Provides
    @Singleton
    fun shutter(connection: GlassesConnection): Shutter = Shutter(connection)

    @Provides
    @Singleton
    fun assistantConfig(@ApplicationContext context: Context): AssistantConfigStore = AssistantConfigStore(context)

    @Provides
    @Singleton
    fun chatGptPlan(@ApplicationContext context: Context, config: AssistantConfigStore): ChatGptPlan = ChatGptPlan(context, config)

    @Provides
    @Singleton
    fun mcpStore(@ApplicationContext context: Context): McpStore = McpStore(context)

    @Provides
    @Singleton
    fun mcpHub(@ApplicationContext context: Context, store: McpStore): McpHub = McpHub(context, store)

    @Provides
    @Singleton
    fun diary(@ApplicationContext context: Context): Diary =
        Diary(File(context.filesDir, "assistant"), File(context.filesDir, "assistant_turns.json"), File(context.cacheDir, "assistant"))

    @Provides
    @Singleton
    fun assistant(
        @ApplicationContext context: Context,
        connection: GlassesConnection,
        config: AssistantConfigStore,
        airship: AirshipReceiver,
        live: LiveStream,
        media: MediaImport,
        photos: GlassesPhotos,
        settings: GlassesSettings,
        diary: Diary,
        hub: McpHub,
        hearing: Hearing,
        glassesConfig: GlassesConfig,
        phone: PhoneActions,
        camera: AssistantCamera,
        kitVoices: KitVoices,
        kitTools: KitTools,
        chatGpt: ChatGptPlan,
        line: PhoneLine,
    ): Assistant = Assistant(
        context, connection, Voice(context), Brain(config, diary, hub, phone, kitTools, chatGpt, line), config, airship, diary,
        liveSession = kotlinx.coroutines.flow.merge(live.wifiSession, media.wifiSession),
        liveFrame = live::frameNow,
        camera = camera,
        glassesPhotos = photos,
        glassesVoice = { settings.value("assistant_voice_id") },
        liveAiDetailed = { asBool(settings.value("detailed_responses_live_ai_enabled")) },
        hearing = hearing,
        processingTimeoutS = { (glassesConfig.state.value.values[PROCESSING_TIMEOUT] as? Number)?.toLong() },
        phone = phone,
        display = { isDisplayBuild(connection.state.value.info?.build) },
        cameraAction = camera::act,
        apps = kitVoices,
    )

    @Provides
    @Singleton
    fun glassesPhotos(): GlassesPhotos = GlassesPhotos()

    @Provides
    @Singleton
    fun liveStream(
        @ApplicationContext context: Context,
        connection: GlassesConnection,
        receiver: StreamReceiver,
        store: IdentityStore,
        hosts: SessionHostFactory,
        meter: LinkMeter,
        outputs: LiveOutputs,
        networks: GlassesWifi,
    ): LiveStream = LiveStream(context, connection, receiver, store, hosts, meter, outputs, networks)

    @Provides
    @Singleton
    fun liveOutputs(@ApplicationContext context: Context, albums: Albums): LiveOutputs = LiveOutputs(context, albums)

    @Provides
    @Singleton
    fun albums(@ApplicationContext context: Context): Albums = Albums(context)

    @Provides
    @Singleton
    fun liveSettings(@ApplicationContext context: Context): LiveSettingsStore = LiveSettingsStore(context)

    @Provides
    @Singleton
    fun glassesConnection(store: IdentityStore, hosts: SessionHostFactory): GlassesConnection =
        GlassesConnection(store, hosts)

    @Provides
    @Singleton
    fun mediaImport(
        @ApplicationContext context: Context,
        connection: GlassesConnection,
        airship: AirshipReceiver,
        store: IdentityStore,
        hosts: SessionHostFactory,
        albums: Albums,
    ): MediaImport = MediaImport(context, albums, connection, airship, store, hosts)

    @Provides
    @Singleton
    fun glassesConfig(
        @ApplicationContext context: Context,
        connection: GlassesConnection,
        airship: AirshipReceiver,
        media: MediaImport,
    ): GlassesConfig = GlassesConfig(context, connection, airship, media)

    @Provides
    @Singleton
    fun screencast(connection: GlassesConnection, config: GlassesConfig, live: LiveStream): Screencast =
        Screencast(connection, config, live)

    @Provides
    @Singleton
    fun glassesSettings(connection: GlassesConnection, drive: RlDriveResponder): GlassesSettings =
        GlassesSettings(connection, drive)

    @Provides
    @Singleton
    fun glassesWifi(connection: GlassesConnection): GlassesWifi = GlassesWifi(connection)
}
