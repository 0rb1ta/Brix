package app.brix.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.brix.core.withPriority
import app.brix.core.ConnectionPriority
import app.brix.core.AppSettings
import app.brix.core.Ids
import app.brix.core.Scene
import app.brix.core.ServerProfile
import app.brix.core.ServerType
import app.brix.core.SettingsLoadNotice
import app.brix.core.SettingsStore
import app.brix.core.StreamProfile
import app.brix.core.defaultConnectionPriorities
import app.brix.core.QuickButtonConfig
import app.brix.core.AppearanceSettings
import app.brix.core.AdvancedSettings
import app.brix.core.AudioSettings
import app.brix.core.HudConfig
import app.brix.core.CameraDefaults
import app.brix.core.SceneWidget
import app.brix.core.WidgetKind
import app.brix.core.ChatSettings
import app.brix.core.MoblinkSettings
import app.brix.core.StreamPreset
import app.brix.core.KickIntegration
import app.brix.core.TwitchIntegration
import app.brix.streaming.kick.KickSession
import app.brix.streaming.chat.OkHttpKickChannelResolver
import app.brix.streaming.twitch.TWITCH_RTMP_INGEST
import app.brix.streaming.twitch.TwitchSession
import app.brix.core.defaultAppSettings
import app.brix.core.withStreamProfilesEnsured
import app.brix.core.newServerEnabled
import app.brix.core.removeServerProfile
import app.brix.core.upsertServerProfile
import app.brix.core.secrets.AndroidSecretKey
import app.brix.core.secrets.SecretVault
import app.brix.core.secrets.TwitchTokenStore
import app.brix.core.secrets.TwitchTokens
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SettingsStore.create(application)

    /** Контекст приложения для остановки службы эфира: `application` из
     *  [AndroidViewModel] в этой версии lifecycle приватный, а параметр
     *  конструктора внутри функций недоступен. */
    private val appContext = application.applicationContext

    /** Секреты лежат отдельно от настроек, зашифрованными. Ключ создаётся лениво:
     *  Android Keystore при первом обращении заметно думает, а главный поток на
     *  старте не должен ждать. */
    private val vault: SecretVault? by lazy {
        runCatching {
            SecretVault(File(application.filesDir, "secrets.bin"), AndroidSecretKey.getOrCreate())
        }.getOrElse { e ->
            Log.e("BrixSecrets", "secret vault unavailable; tokens stay in memory", e)
            null
        }
    }

    private val twitchTokenStore: TwitchTokenStore? by lazy { vault?.let(::TwitchTokenStore) }

    @Volatile
    private var twitchTokens = TwitchTokens()

    /** Twitch с токенами для UI: [settings] хранит только несекретные поля. */
    private val _twitchIntegration = MutableStateFlow(TwitchIntegration())
    val twitchIntegration: StateFlow<TwitchIntegration> = _twitchIntegration.asStateFlow()

    private fun publishTwitchIntegration() {
        _twitchIntegration.value = _settings.value.twitch.withTokens(
            twitchTokens.access,
            twitchTokens.refresh,
            twitchTokens.expiresAtMs,
        )
    }

    private fun readStoredTokens(): TwitchTokens =
        runCatching { twitchTokenStore?.read() ?: TwitchTokens() }.getOrElse { e ->
            Log.w("BrixSecrets", "twitch token read failed", e)
            TwitchTokens()
        }

    private fun writeStoredTokens(tokens: TwitchTokens): Boolean {
        val store = twitchTokenStore ?: return false
        return runCatching { store.write(tokens) }.getOrElse { e ->
            Log.w("BrixSecrets", "twitch token write failed", e)
            false
        }
    }

    // Start from defaults so the first composition is instant, then load the
    // persisted settings off the main thread (H13: a synchronous disk + JSON
    // read in the ViewModel constructor blocked the UI on cold start).
    /**
     * Тот самый объект-заглушка, с которого начинается жизнь до чтения диска.
     *
     * Хранится отдельно, чтобы по нему можно было спросить «а это уже настоящие
     * настройки или ещё подстава» — сравнением ПО ССЫЛКЕ. Флаг [settingsLoaded] на
     * этот вопрос не отвечает: он живёт в своём потоке и поднимается раньше, чем
     * новые настройки доходят до экрана. В эту щель успевал нарисоваться экран
     * «добавьте сервер» при каждом запуске (14.09, поймано метками в логе:
     * `settingsLoaded=true профилей=0` при трёх профилях в модели).
     */
    private val placeholder = defaultAppSettings()

    /** Настоящие ли это настройки, или ещё заглушка до чтения диска. */
    fun isPlaceholder(candidate: AppSettings): Boolean = candidate === placeholder

    private val _settings = MutableStateFlow(placeholder)
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    // Distinguishes "still the placeholder defaultAppSettings()" from a real
    // (possibly identical-looking) loaded value — MainActivity's language-
    // change recreate() effect needs this to avoid treating the placeholder
    // -> real-settings transition on every cold start as a language change.
    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    /** Запись на диск сорвалась — предупреждаем один раз на серию провалов. */
    private val _settingsSaveFailed = MutableStateFlow(false)
    val settingsSaveFailed: StateFlow<Boolean> = _settingsSaveFailed.asStateFlow()

    @Volatile
    private var saveFailureReported = false

    fun dismissSettingsSaveFailure() {
        _settingsSaveFailed.value = false
    }

    private fun reportSaveResult(saved: Boolean) {
        if (saved) {
            saveFailureReported = false
            // Диалог мог уже висеть — запись прошла, закрываем.
            _settingsSaveFailed.value = false
            return
        }
        // Успешное сохранение снова разрешает предупредить.
        if (!saveFailureReported) {
            saveFailureReported = true
            _settingsSaveFailed.value = true
        }
    }

    /** Настройки не прочитались — об этом надо сказать, а не молча показать
     *  пустой список серверов. */
    private val _settingsLoadNotice = MutableStateFlow<SettingsLoadNotice?>(null)
    val settingsLoadNotice: StateFlow<SettingsLoadNotice?> = _settingsLoadNotice.asStateFlow()

    fun dismissSettingsLoadNotice() {
        _settingsLoadNotice.value = null
    }

    // Single-threaded save queue: two rapid mutations must hit the disk in
    // mutation order, otherwise an older snapshot can overwrite a newer one.
    // The conflated state is read INSIDE the queued coroutine.
    private val saveDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** Миграция токенов просит записать очищенный JSON через очередь. */
    private var migrationNeedsSave = false

    private val _kickViewers = MutableStateFlow<Int?>(null)
    val kickViewers: StateFlow<Int?> = _kickViewers.asStateFlow()

    val twitch = TwitchSession(
        scope = viewModelScope,
        read = {
            _settings.value.twitch.copy(
                accessToken = twitchTokens.access,
                refreshToken = twitchTokens.refresh,
                expiresAtMs = twitchTokens.expiresAtMs,
            )
        },
        write = { value ->
            val tokens = TwitchTokens(value.accessToken, value.refreshToken, value.expiresAtMs)
            twitchTokens = tokens
            viewModelScope.launch(saveDispatcher) {
                if (!writeStoredTokens(tokens)) {
                    if (tokens.blank) {
                        Log.w("BrixSecrets", "twitch tokens not cleared from vault")
                    } else {
                        Log.w("BrixSecrets", "twitch tokens not saved to vault")
                    }
                }
            }
            // В настройках остаются только не секретные поля: кто вошёл, права,
            // срок. Так токен не попадает ни в JSON, ни в диагностику.
            _settings.value = _settings.value.copy(
                twitch = value.copy(accessToken = "", refreshToken = "", expiresAtMs = 0),
            )
            publishTwitchIntegration()
            persist()
        },
    )

    init {
        viewModelScope.launch { app.brix.streaming.DeviceCapabilities.load(application) }
        viewModelScope.launch(Dispatchers.IO) {
            _settings.value = loadSettings()
            publishTwitchIntegration()
            if (migrationNeedsSave) {
                migrationNeedsSave = false
                viewModelScope.launch(saveDispatcher) {
                    if (!store.save(_settings.value)) {
                        Log.w("BrixSecrets", "plaintext tokens not wiped yet; will retry on next launch or save")
                    }
                }
            }
            _settingsLoaded.value = true
            // Зрители нужны только в эфире: вне его опрос раз в минуту будил
            // сеть впустую, в том числе со свёрнутым приложением (аудит 23.09).
            twitch.startBackground { _settings.value.hud.showViewers && isLive() }
        }
        viewModelScope.launch {
            val kick = OkHttpKickChannelResolver()
            while (true) {
                val s = _settings.value
                val slug = s.chat.kickChannelFor(s.kick)
                _kickViewers.value = if (s.hud.showViewers && s.chat.kickEnabled && slug.isNotEmpty() && isLive()) {
                    kick.viewers(slug)
                } else {
                    null
                }
                delay(60_000)
            }
        }
    }

    private fun isLive(): Boolean = app.brix.streaming.StreamController.current()?.isStreaming == true

    /**
     * Сделать сервер активным, погасив эфир на прежнем. Сначала гаснет поток,
     * потом меняется сервер, иначе HUD покажет новый адрес при живом старом.
     */
    fun switchActiveServer(id: String) {
        viewModelScope.launch {
            stopStreamIfActive()
            setActiveServer(id)
        }
    }

    private suspend fun stopStreamIfActive() {
        val current = app.brix.streaming.StreamController.current()
        val status = current?.state?.value?.status
        if (current != null && status != null && status != app.brix.streaming.StreamStatus.Idle) {
            withContext(Dispatchers.IO) { current.stop() }
            app.brix.streaming.StreamService.stop(appContext)
        }
    }

    /** Эфир не в Idle — смену сервера надо подтверждать. */
    fun isStreamActive(): Boolean {
        val status = app.brix.streaming.StreamController.current()?.state?.value?.status ?: return false
        return status != app.brix.streaming.StreamStatus.Idle
    }

    /** То же состояние, но реактивное — для текстов диалогов, открытых во время эфира. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val streamActive: StateFlow<Boolean> = app.brix.streaming.StreamController.currentFlow
        .flatMapLatest { streamer ->
            streamer?.state ?: flowOf(app.brix.streaming.StreamState())
        }
        .map { it.status != app.brix.streaming.StreamStatus.Idle }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val kick = KickSession(
        scope = viewModelScope,
        read = { _settings.value.kick },
        write = { value ->
            _settings.value = _settings.value.copy(kick = value)
            persist()
        },
    )

    fun updateKick(value: KickIntegration, commit: Boolean = true) {
        _settings.value = _settings.value.copy(kick = value)
        if (commit) persist()
    }

    suspend fun addKickServer(): Boolean {
        val target = kick.streamTarget() ?: return false
        val s = _settings.value
        val existing = s.serverProfiles.firstOrNull { it.type == ServerType.RTMP && it.name == "Kick" }
        val profile = existing?.copy(baseUrl = target.url, streamId = target.key) ?: ServerProfile(
            id = Ids.newId(),
            name = "Kick",
            type = ServerType.RTMP,
            baseUrl = target.url,
            streamId = target.key,
            enabled = newServerEnabled(s.serverProfiles),
        )
        saveServerProfile(profile)
        return true
    }

    fun updateTwitchWants(value: TwitchIntegration) {
        _settings.value = _settings.value.copy(
            twitch = value.copy(accessToken = "", refreshToken = "", expiresAtMs = 0),
        )
        publishTwitchIntegration()
        persist()
    }

    suspend fun addTwitchServer(): Boolean {
        val key = twitch.streamKey() ?: return false
        val s = _settings.value
        val existing = s.serverProfiles.firstOrNull { it.type == ServerType.RTMP && it.baseUrl == TWITCH_RTMP_INGEST }
        val profile = existing?.copy(streamId = key) ?: ServerProfile(
            id = Ids.newId(),
            name = "Twitch",
            type = ServerType.RTMP,
            baseUrl = TWITCH_RTMP_INGEST,
            streamId = key,
            enabled = newServerEnabled(s.serverProfiles),
        )
        saveServerProfile(profile)
        return true
    }

    private fun loadSettings(): AppSettings {
        val result = store.load()
        result.exceptionOrNull()?.let { e ->
            Log.e("SettingsViewModel", "Settings file corrupt, resetting to defaults", e)
        }
        store.lastLoadNotice?.let { notice ->
            Log.w("SettingsViewModel", "settings load notice=$notice copy=${store.lastBrokenCopyName}")
            _settingsLoadNotice.value = notice
        }
        // Восстановление из .bak пишет файл обратно; если не вышло — об этом тоже надо сказать.
        if (store.lastSaveFailed) reportSaveResult(false)
        // Пустой список профилей чинится подстановкой одного профиля, а не
        // сбросом всего файла: серверы, оверлеи и раскладка кнопок к нему
        // отношения не имеют и терять их незачем.
        return migrateTwitchTokens(result.getOrNull()?.withStreamProfilesEnsured() ?: defaultAppSettings())
    }

    /** Первый запуск после обновления: токены из JSON переезжают в хранилище. */
    private fun migrateTwitchTokens(settings: AppSettings): AppSettings {
        twitchTokens = readStoredTokens()
        val plain = settings.twitch
        val hasPlainTokens = plain.accessToken.isNotBlank() || plain.refreshToken.isNotBlank()
        if (!hasPlainTokens) return settings
        // Более свежие токены главнее: так переживает сценарий «откат версии, вход
        // заново, обновление» — старый APK положил новые токены в JSON.
        val plainIsNewer = plain.expiresAtMs > twitchTokens.expiresAtMs
        if (hasPlainTokens && plain.refreshToken.isNotBlank() && (twitchTokens.blank || plainIsNewer)) {
            val moved = TwitchTokens(plain.accessToken, plain.refreshToken, plain.expiresAtMs)
            if (!writeStoredTokens(moved)) {
                // Не стираем единственную копию токенов, если vault не записался:
                // попробуем перенести их при следующем запуске.
                twitchTokens = moved
                Log.w("BrixSecrets", "twitch tokens not moved to vault; will retry")
                return settings
            }
            twitchTokens = moved
            Log.w("BrixSecrets", "twitch tokens moved to the vault")
        }
        val cleaned = settings.copy(
            twitch = plain.copy(accessToken = "", refreshToken = "", expiresAtMs = 0),
        )
        migrationNeedsSave = true
        return cleaned
    }

    /** Persist to disk on a background thread — never blocks the main loop. */
    private fun persist() {
        viewModelScope.launch(saveDispatcher) {
            reportSaveResult(store.save(_settings.value))
        }
    }

    private var debouncedPersistJob: Job? = null

    /**
     * Отложенная запись для действий, которые пользователь делает подряд.
     *
     * `store.save` — это сериализация всего файла настроек, `fsync` и копия в
     * `.bak`. На тумблере в списке серверов каждый тап запускал такую запись, и
     * при быстром переключении они выстраивались в очередь на однопоточном
     * диспетчере: интерфейс отвечал, а состояние догоняло рывками. Память
     * обновляем сразу, на диск пишем один раз, когда человек закончил.
     */
    private fun persistDebounced(delayMs: Long = 400) {
        debouncedPersistJob?.cancel()
        debouncedPersistJob = viewModelScope.launch(saveDispatcher) {
            delay(delayMs)
            reportSaveResult(store.save(_settings.value))
        }
    }

    /**
     * Сделать сервер активным — остальные выключаются.
     *
     * Ровно один активный, потому что так работает само приложение: экран эфира
     * берёт `enabledServers.firstOrNull()`, а переключателя серверов там нет.
     * Включить несколько было можно, но вещал всё равно первый по списку —
     * остальные оставались мёртвым грузом, а флажок обещал не то, что делал.
     * Отсюда и радиокнопка вместо тумблера: она не даёт выразить состояние,
     * которого у приложения нет.
     */
    fun setActiveServer(id: String) {
        _settings.value = _settings.value.copy(
            serverProfiles = _settings.value.serverProfiles.map { it.copy(enabled = it.id == id) },
        )
        persistDebounced()
    }

    /** Writes whatever is currently in [_settings] to disk right now. For
     *  fields updated live with `commit = false` (Moblink text fields,
     *  connection-priority sliders) — the in-memory state (and anything
     *  reading it, e.g. Moblink's live port/weight) updates on every
     *  keystroke/drag step, but the full serialize+fsync+`.bak` copy only
     *  needs to happen once, when the user is done editing (H: this used to
     *  fire on every keystroke and every slider step). */
    fun flush() {
        persist()
    }

    fun saveStreamProfile(profile: StreamProfile) {
        _settings.value = _settings.value.copy(
            streamProfiles = _settings.value.streamProfiles
                .filterNot { it.id == profile.id } + profile,
        )
        persist()
    }

    fun deleteStreamProfile(id: String) {
        val current = _settings.value
        val remaining = current.streamProfiles.filterNot { it.id == id }
        _settings.value = current.copy(
            streamProfiles = remaining,
            selectedStreamProfileId = if (current.selectedStreamProfileId == id) {
                remaining.firstOrNull()?.id
            } else {
                current.selectedStreamProfileId
            },
        )
        persist()
    }

    fun selectStreamProfile(id: String) {
        _settings.value = _settings.value.copy(selectedStreamProfileId = id)
        persist()
    }

    fun saveServerProfile(profile: ServerProfile) {
        // Порядок и «активен ровно один» — правила в core, с тестами.
        _settings.value = _settings.value.copy(
            serverProfiles = upsertServerProfile(_settings.value.serverProfiles, profile),
        )
        persist()
    }

    fun deleteServerProfile(id: String) {
        val deletingActive = _settings.value.serverProfiles.any { it.id == id && it.enabled }
        if (deletingActive && isStreamActive()) {
            viewModelScope.launch {
                stopStreamIfActive()
                deleteServerNow(id)
            }
        } else {
            deleteServerNow(id)
        }
    }

    private fun deleteServerNow(id: String) {
        _settings.value = _settings.value.copy(
            serverProfiles = removeServerProfile(_settings.value.serverProfiles, id),
        )
        persist()
    }

    /** Adds profiles from a `brix://`/`moblin://` deep link (see
     *  [app.brix.core.SettingsDeepLink]) — appends, never replaces existing
     *  profiles, since the whole point is combining configs from multiple
     *  devices, not letting one silently clobber the other. Quick-button
     *  layout, if present, DOES replace — it's a single, device-wide
     *  setting, not a list to merge into. */
    fun importSharedConfig(config: app.brix.core.SharedConfig) {
        val current = _settings.value
        _settings.value = current.copy(
            streamProfiles = current.streamProfiles + config.streamProfiles,
            serverProfiles = app.brix.core.mergeImportedServers(current.serverProfiles, config.serverProfiles),
            quickButtons = config.quickButtons ?: current.quickButtons,
            selectedStreamProfileId = current.selectedStreamProfileId
                ?: config.streamProfiles.firstOrNull()?.id,
        )
        persist()
    }

    fun updateQuickButtons(config: QuickButtonConfig) {
        _settings.value = _settings.value.copy(quickButtons = config)
        persist()
    }

    fun updateCameraDefaults(camera: CameraDefaults) {
        _settings.value = _settings.value.copy(cameraDefaults = camera)
        persist()
    }

    fun updateAppearance(appearance: AppearanceSettings) {
        _settings.value = _settings.value.copy(appearance = appearance)
        persist()
    }

    fun updateHud(hud: HudConfig) {
        _settings.value = _settings.value.copy(hud = hud)
        persist()
    }

    fun updateAdvanced(advanced: AdvancedSettings) {
        _settings.value = _settings.value.copy(advanced = advanced)
        persist()
    }

    fun saveWidget(config: SceneWidget) {
        // Порядок в списке сохраняем: filterNot+plus переставлял бы правленый
        // виджет в конец на каждом сохранении, и список тасовался бы сам собой.
        val current = _settings.value.widgets
        val updated = if (current.any { it.id == config.id }) {
            current.map { if (it.id == config.id) config else it }
        } else {
            current + config
        }
        _settings.value = _settings.value.copy(widgets = updated)
        persist()
    }

    fun deleteWidget(id: String) {
        _settings.value = _settings.value.copy(
            widgets = _settings.value.widgets.filterNot { it.id == id },
            // Ссылки в сценах чистим тем же движением: иначе сцена держит
            // идентификатор удалённого виджета, и он всплывает при импорте
            // настроек или при возврате виджета с тем же id.
            scenes = _settings.value.scenes.map { it.copy(widgetIds = it.widgetIds.filterNot { w -> w == id }) },
        )
        persist()
    }

    /** [commit] = false for a live keystroke update (Moblink port/password/
     *  weight fields): the value is applied to in-memory state right away —
     *  MoblinkServer picks it up on the next start/reconfigure — but not
     *  persisted. Callers flush() once editing is done (focus lost / screen
     *  left). */
    fun updateMoblink(settings: MoblinkSettings, commit: Boolean = true) {
        _settings.value = _settings.value.copy(moblink = settings)
        if (commit) persist()
    }

    fun updateChat(settings: ChatSettings, commit: Boolean = true) {
        _settings.value = _settings.value.copy(chat = settings)
        if (commit) persist()
    }

    fun saveCustomPreset(preset: StreamPreset) {
        _settings.value = _settings.value.copy(
            customPresets = _settings.value.customPresets.filterNot { it.name == preset.name } + preset,
        )
        persist()
    }

    /**
     * Итог мастера первого запуска — одной записью.
     *
     * Сервер и качество пишутся вместе с признаком «пройден», а не по шагам:
     * иначе закрытое на середине приложение оставило бы половину настроек и
     * снова открыло бы мастер поверх них. Сервер, если задан, сразу делается
     * единственным активным — экран эфира берёт первый включённый.
     */
    fun completeOnboarding(server: ServerProfile?, preset: StreamPreset?) {
        val s = _settings.value
        val servers = if (server == null) {
            s.serverProfiles
        } else {
            s.serverProfiles.map { it.copy(enabled = false) } + server.copy(enabled = true)
        }
        val profiles = if (preset == null) {
            s.streamProfiles
        } else {
            s.streamProfiles.map { p ->
                if (p.id != s.selectedStreamProfileId) {
                    p
                } else {
                    p.copy(
                        video = p.video.copy(
                            width = preset.width,
                            height = preset.height,
                            fps = preset.fps,
                            bitrateKbps = preset.videoBitrateKbps,
                        ),
                    )
                }
            }
        }
        _settings.value = s.copy(serverProfiles = servers, streamProfiles = profiles, onboardingDone = true)
        persist()
    }

    /**
     * Мастер первого запуска, ветка «перенести из другого Brix или Moblin».
     *
     * В отличие от [importSharedConfig] (он дописывает к существующему), здесь
     * ставить поверх нечего: у свежей установки один профиль «Default», и
     * человек пришёл именно со своими настройками. Поэтому выбираем
     * привезённый профиль, а активным делаем первый включённый сервер — ровно
     * один, как требует экран эфира (см. [setActiveServer]).
     */
    fun completeOnboardingWithImport(config: app.brix.core.SharedConfig) {
        val s = _settings.value
        val activeId = (config.serverProfiles.firstOrNull { it.enabled } ?: config.serverProfiles.firstOrNull())?.id
        val profiles = config.streamProfiles.ifEmpty { s.streamProfiles }
        _settings.value = s.copy(
            streamProfiles = profiles,
            selectedStreamProfileId = profiles.firstOrNull()?.id ?: s.selectedStreamProfileId,
            serverProfiles = s.serverProfiles.map { it.copy(enabled = false) } +
                config.serverProfiles.map { it.copy(enabled = it.id == activeId) },
            quickButtons = config.quickButtons ?: s.quickButtons,
            onboardingDone = true,
        )
        persist()
    }

    fun deleteCustomPreset(name: String) {
        _settings.value = _settings.value.copy(
            customPresets = _settings.value.customPresets.filterNot { it.name == name },
        )
        persist()
    }


    /** [commit] = false while a Slider is being dragged: state updates so the
     *  UI (share %, switch) reflects the new weight instantly, but the
     *  serialize+fsync+`.bak` write is deferred to onValueChangeFinished. */
    fun updateConnectionPriority(
        profileId: String,
        name: String,
        enabled: Boolean,
        weight: Int,
        commit: Boolean = true,
    ) {
        val current = _settings.value
        val updated = current.streamProfiles.map { profile ->
            if (profile.id != profileId) return@map profile
            // Правило и его тест — в core (ProfileEditing.kt).
            profile.copy(srtConnectionPriorities = profile.srtConnectionPriorities.withPriority(name, enabled, weight))
        }
        _settings.value = current.copy(streamProfiles = updated)
        if (commit) persist()
    }

    /** [commit] = false, пока тянут ползунок усиления: память обновляется на
     *  каждый шаг, а полная запись файла с fsync — один раз, когда отпустили. */
    // --- Сцены ---
    //
    // Модель Scene и поля AppSettings.scenes/selectedSceneId лежали в коде с
    // самого начала и не читались НИКЕМ: четвёртый за сегодня случай мёртвой
    // модели. Здесь они наконец оживают.

    fun saveScene(scene: Scene) {
        val current = _settings.value.scenes
        val updated = if (current.any { it.id == scene.id }) {
            current.map { if (it.id == scene.id) scene else it }
        } else {
            current + scene
        }
        _settings.value = _settings.value.copy(
            scenes = updated,
            // Первая созданная сцена сразу становится активной: сцена, которую
            // никто не выбрал, ничего не делает, и человек решил бы, что не
            // работает.
            selectedSceneId = _settings.value.selectedSceneId ?: scene.id,
        )
        persist()
    }

    fun deleteScene(id: String) {
        val current = _settings.value
        val remaining = current.scenes.filterNot { it.id == id }
        _settings.value = current.copy(
            scenes = remaining,
            selectedSceneId = if (current.selectedSceneId == id) remaining.firstOrNull()?.id else current.selectedSceneId,
        )
        persist()
    }

    fun selectScene(id: String?) {
        _settings.value = _settings.value.copy(selectedSceneId = id)
        persist()
    }

    fun updateAudio(audio: AudioSettings, commit: Boolean = true) {
        _settings.value = _settings.value.copy(audio = audio)
        if (commit) persist()
    }
}

fun newStreamProfile(name: String): StreamProfile =
    StreamProfile(id = Ids.newId(), name = name)

fun newWidget(kind: WidgetKind): SceneWidget =
    SceneWidget(id = Ids.newId(), kind = kind)

fun newServerProfile(name: String, url: String): ServerProfile =
    ServerProfile(
        id = Ids.newId(),
        name = name,
        type = if (url.startsWith("srtla://")) ServerType.SRTLA else ServerType.RTMP,
        url = url,
        baseUrl = url,
    )
