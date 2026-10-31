package it.persoft.lunaultra.protocol

import it.persoft.lunaultra.data.PhotoSettings
import it.persoft.lunaultra.data.VideoSettings

/**
 * Composizione dei corpi protobuf dei comandi.
 *
 * Sono funzioni pure — byte in uscita, nessuna sessione — così i payload si possono confrontare
 * nei test con quelli osservati nel traffico dell'app ufficiale.
 */
object LunaMessages {

    /** `GetOptions { repeated OptionType option_types = 1 }` */
    fun getOptions(vararg types: Int): ByteArray {
        val writer = ProtoWriter()
        types.forEach { writer.int32(FIELD_OPTION_TYPES, it) }
        return writer.toByteArray()
    }

    /** `StartCapture { CaptureMode mode = 1 }` */
    fun startCapture(mode: Int): ByteArray = ProtoWriter().int32(1, mode).toByteArray()

    /** `StopCapture { ExtraMetadata extra_metadata = 1; CaptureMode mode = 2 }` */
    fun stopCapture(mode: Int): ByteArray = ProtoWriter().int32(2, mode).toByteArray()

    /** `StartTimelapse` / `StopTimelapse`, entrambi `{ TimelapseMode mode = 1 }` */
    fun timelapseMode(mode: Int): ByteArray = ProtoWriter().int32(1, mode).toByteArray()

    /**
     * `SetTimelapseOptions { TimelapseOptions timelapse_options = 1; TimelapseMode mode = 2 }`
     * con `TimelapseOptions { uint32 duration = 1; uint32 lapseTime = 2 }`.
     */
    fun setTimelapseOptions(durationSeconds: Int, intervalSeconds: Int, mode: Int): ByteArray =
        ProtoWriter()
            .message(1) {
                int32(LunaProtocolCodes.TimelapseOptionsField.DURATION, durationSeconds.coerceAtLeast(0))
                int32(LunaProtocolCodes.TimelapseOptionsField.LAPSE_TIME, intervalSeconds.coerceAtLeast(1))
            }
            .int32(2, mode)
            .toByteArray()

    /**
     * `TakePicture { Mode mode = 1; ...; bool isInstaPanoEnabled = 5 }`
     *
     * `Mode` è `TakePicture.Mode`, non `CaptureMode`: qui lo scatto normale è 0, mentre 1 è il
     * bracketing di esposizione. Sono due enum diversi con nomi simili.
     */
    fun takePicture(mode: Int, instaPano: Boolean = false): ByteArray {
        val writer = ProtoWriter().int32(1, mode)
        // Il campo si manda solo quando serve: la panoramica la decide la sotto-modalità della
        // camera, e ripetere `false` a ogni scatto è un modo di litigarci.
        if (instaPano) writer.bool(5, true)
        return writer.toByteArray()
    }

    /**
     * `SetOptions { repeated OptionType option_types = 1; Options value = 2 }` con un solo
     * campo dentro `Options`. È così che si cambia modalità: sotto-modalità foto o video.
     */
    fun setOption(optionType: Int, field: Int, value: Int): ByteArray =
        ProtoWriter()
            .int32(FIELD_OPTION_TYPES, optionType)
            .message(FIELD_OPTIONS_VALUE) { int32(field, value) }
            .toByteArray()

    /**
     * `SetPhotographyOptions { repeated PhotographyOptionType option_types = 1;
     * PhotographyOptions value = 2; FunctionMode function_mode = 3 }`.
     *
     * Il `function_mode` non è decorativo: le impostazioni fotografiche sono memorizzate per
     * modalità, e senza dirlo si scrive nella modalità sbagliata.
     */
    fun setPhotographyOption(optionType: Int, field: Int, value: Int, functionMode: Int): ByteArray =
        ProtoWriter()
            .int32(1, optionType)
            .message(2) { int32(field, value) }
            .int32(3, functionMode)
            .toByteArray()

    /**
     * Le regolazioni del pannello Foto in una sola richiesta. Riduce il ritardo prima dello
     * scatto e impedisce che modalità e singole opzioni si applichino in ordine parziale.
     */
    fun setPhotoControls(value: PhotoSettings, functionMode: Int): ByteArray {
        val manual = value.proMode
        val kelvin = if (manual) value.whiteBalanceKelvin else 0
        return ProtoWriter()
            .int32(1, LunaProtocolCodes.PhotographyOptionType.BRIGHTNESS)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.EXPOSURE_BIAS)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.WHITE_BALANCE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.RAW_CAPTURE_TYPE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.WHITE_BALANCE_VALUE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.ZOOM_SCALE)
            .message(2) {
                sint32(LunaProtocolCodes.PhotographyOptionsField.BRIGHTNESS, if (manual) value.brightness else 0)
                sint32(
                    LunaProtocolCodes.PhotographyOptionsField.EXPOSURE_BIAS,
                    if (manual) value.exposureBiasThirds else 0,
                )
                int32(
                    LunaProtocolCodes.PhotographyOptionsField.WHITE_BALANCE,
                    if (kelvin == 0) LunaProtocolCodes.WhiteBalance.AUTO
                    else LunaProtocolCodes.WhiteBalance.MANUAL_KELVIN,
                )
                int32(LunaProtocolCodes.PhotographyOptionsField.RAW_CAPTURE_TYPE, value.rawCaptureType)
                int32(LunaProtocolCodes.PhotographyOptionsField.WHITE_BALANCE_VALUE, kelvin)
                double(LunaProtocolCodes.PhotographyOptionsField.ZOOM_SCALE, value.zoomScale.toDouble())
            }
            .int32(3, functionMode)
            .toByteArray()
    }

    /** Lo zoom è un double e deve essere applicato al function mode attualmente selezionato. */
    fun setZoomScale(scale: Int, functionMode: Int): ByteArray =
        ProtoWriter()
            .int32(1, LunaProtocolCodes.PhotographyOptionType.ZOOM_SCALE)
            .message(2) {
                double(LunaProtocolCodes.PhotographyOptionsField.ZOOM_SCALE, scale.toDouble())
            }
            .int32(3, functionMode)
            .toByteArray()

    /**
     * Imposta la combinazione risoluzione/FPS della registrazione. Nel protocollo non sono due
     * valori indipendenti: entrambi vivono nell'enum `VideoResolution` del campo 31.
     */
    fun setVideoProfile(profileCode: Int, functionMode: Int): ByteArray =
        setPhotographyOption(
            optionType = LunaProtocolCodes.PhotographyOptionType.RECORD_RESOLUTION,
            field = LunaProtocolCodes.PhotographyOptionsField.RECORD_RESOLUTION,
            value = profileCode,
            functionMode = functionMode,
        )

    /**
     * Regolazioni Pro video rimisurate sulla Luna Ultra. ISO e otturatore vivono nei due
     * `ExposureOptions` (campi 20/21): il vecchio `exposure_manual` viene accettato ma poi
     * torna al valore precedente, quindi qui non viene usato.
     */
    fun setVideoControls(value: VideoSettings, functionMode: Int): ByteArray {
        val pro = value.proMode
        val iso = if (pro) value.iso else 0
        val shutter = if (pro) value.shutterSeconds else 0.0
        val program = when {
            iso == 0 && shutter == 0.0 -> LunaProtocolCodes.ExposureProgram.AUTO
            iso == 0 -> LunaProtocolCodes.ExposureProgram.SHUTTER_PRIORITY
            shutter == 0.0 -> LunaProtocolCodes.ExposureProgram.ISO_PRIORITY
            else -> LunaProtocolCodes.ExposureProgram.MANUAL
        }
        val exposureMode = if (program == LunaProtocolCodes.ExposureProgram.MANUAL) {
            LunaProtocolCodes.ExposureMode.MANUAL
        } else {
            LunaProtocolCodes.ExposureMode.AUTO
        }
        val kelvin = if (pro) value.whiteBalanceKelvin else 0

        return ProtoWriter()
            .int32(1, LunaProtocolCodes.PhotographyOptionType.RECORD_RESOLUTION)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.EXPOSURE_MODE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.STILL_EXPOSURE_OPTIONS)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.VIDEO_EXPOSURE_OPTIONS)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.EXPOSURE_BIAS)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.WHITE_BALANCE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.WHITE_BALANCE_VALUE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.SHARPNESS)
            .message(2) {
                int32(LunaProtocolCodes.PhotographyOptionsField.RECORD_RESOLUTION, value.profileCode)
                int32(LunaProtocolCodes.PhotographyOptionsField.EXPOSURE_MODE, exposureMode)
                message(LunaProtocolCodes.PhotographyOptionsField.STILL_EXPOSURE_OPTIONS) {
                    int32(LunaProtocolCodes.ExposureOptionsField.PROGRAM, program)
                    int32(LunaProtocolCodes.ExposureOptionsField.ISO, iso)
                    double(LunaProtocolCodes.ExposureOptionsField.SHUTTER_SPEED, shutter)
                }
                message(LunaProtocolCodes.PhotographyOptionsField.VIDEO_EXPOSURE_OPTIONS) {
                    int32(LunaProtocolCodes.ExposureOptionsField.PROGRAM, program)
                    int32(LunaProtocolCodes.ExposureOptionsField.ISO, iso)
                    double(LunaProtocolCodes.ExposureOptionsField.SHUTTER_SPEED, shutter)
                }
                sint32(
                    LunaProtocolCodes.PhotographyOptionsField.EXPOSURE_BIAS,
                    if (pro) value.exposureBiasThirds else 0,
                )
                int32(
                    LunaProtocolCodes.PhotographyOptionsField.WHITE_BALANCE,
                    if (kelvin == 0) LunaProtocolCodes.WhiteBalance.AUTO else LunaProtocolCodes.WhiteBalance.MANUAL_KELVIN,
                )
                int32(LunaProtocolCodes.PhotographyOptionsField.WHITE_BALANCE_VALUE, kelvin)
                int32(LunaProtocolCodes.PhotographyOptionsField.SHARPNESS, value.sharpness)
            }
            .int32(3, functionMode)
            .toByteArray()
    }

    /** Il colore va scritto da solo: affiancargli gamma/filter impedisce alla camera di applicarlo. */
    fun setVideoColorMode(colorMode: Int, functionMode: Int): ByteArray =
        setPhotographyOption(
            LunaProtocolCodes.PhotographyOptionType.COLOR_MODE,
            LunaProtocolCodes.PhotographyOptionsField.COLOR_MODE,
            colorMode,
            functionMode,
        )

    /** Un filtro invece deve ri-affermare il colore nello stesso messaggio per applicarsi subito. */
    fun setVideoFilter(filter: Int, colorMode: Int, functionMode: Int): ByteArray =
        ProtoWriter()
            .int32(1, LunaProtocolCodes.PhotographyOptionType.VIDEO_GAMMA_MODE)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.COLOR_MODE)
            .message(2) {
                int32(LunaProtocolCodes.PhotographyOptionsField.VIDEO_GAMMA_MODE, filter)
                int32(LunaProtocolCodes.PhotographyOptionsField.COLOR_MODE, colorMode)
            }
            .int32(3, functionMode)
            .toByteArray()

    fun setVideoFilterIntensity(intensity: Int, colorMode: Int, functionMode: Int): ByteArray =
        ProtoWriter()
            .int32(1, LunaProtocolCodes.PhotographyOptionType.FILTER_INTENSITY)
            .int32(1, LunaProtocolCodes.PhotographyOptionType.COLOR_MODE)
            .message(2) {
                int32(LunaProtocolCodes.PhotographyOptionsField.FILTER_INTENSITY, intensity)
                int32(LunaProtocolCodes.PhotographyOptionsField.COLOR_MODE, colorMode)
            }
            .int32(3, functionMode)
            .toByteArray()

    /**
     * `StartLiveStream`, con i campi:
     * `2 enableVideo, 6 videoBitrate, 7 resolution, 8 enableGyro, 9 videoBitrate1, 10 resolution1`.
     *
     * I valori sono quelli di una cattura funzionante dell'app ufficiale — risoluzione 9 è
     * `RES_1440_720P30`, 18 è `RES_480_240P30` — e sono lasciati identici di proposito: se la
     * camera rifiuta, significa che non è d'accordo lei, non che abbiamo tirato a indovinare.
     */
    fun startLiveStream(): ByteArray =
        ProtoWriter()
            .int32(2, 1)
            .int32(6, 40)
            .int32(7, 9)
            .int32(8, 1)
            .int32(9, 40)
            .int32(10, 18)
            .toByteArray()

    /**
     * Vettore della levetta del gimbal, ricostruito dalle catture di Insta360Linker.
     *
     * L'interfaccia usa orizzontale/verticale in `-100..100`; la camera usa invece gli assi
     * ruotati `device_x = verticale`, `device_y = orizzontale`. Il segno verticale è stato
     * verificato sulla Luna reale: un valore positivo deve inclinare la camera verso l'alto.
     * Gli assi non nulli sono
     * `sint32` ZigZag dentro il campo 2. Il vettore nullo produce esattamente
     * `08 01 12 00` ed è il comando di stop.
     */
    fun gimbalMove(horizontal: Int, vertical: Int): ByteArray {
        require(horizontal in -100..100) { "Asse orizzontale fuori intervallo: $horizontal" }
        require(vertical in -100..100) { "Asse verticale fuori intervallo: $vertical" }
        val deviceX = vertical
        val deviceY = horizontal
        return ProtoWriter()
            .int32(1, 1)
            .message(2) {
                if (deviceX != 0) sint32(1, deviceX)
                if (deviceY != 0) sint32(2, deviceY)
            }
            .toByteArray()
    }

    /**
     * Azioni del gimbal trasportate dal campo 1 di `GIMBAL_CONTROL`.
     *
     * Le prime tre le abbiamo provate una a una sulla camera con la carta *Azioni del gimbal*.
     * La 5 e la 6 vengono dallo schema `GimbalAction` dell'app ufficiale 2.34.5, estratto da
     * `erik-sutton95/OpenInstaCine` e provato da loro sul firmware 1.1.15: l'app ufficiale non
     * le manda mai, ma il firmware le esegue.
     */
    object GimbalAction {
        /** Vettore continuo della levetta: il payload porta anche il campo 2 con gli assi. */
        const val MOVE = 1

        /**
         * Ritorno al centro, **relativo al lato in cui la camera si trova**.
         *
         * Non è uno zero assoluto: dal fronte ricentra sul fronte, dal selfie ricentra sul
         * selfie. Serve a raddrizzare l'inquadratura, non a sapere da che parte si guarda —
         * ed è il motivo per cui la posizione stimata dopo un [SELFIE_TOGGLE] va ricostruita
         * invece che dedotta.
         */
        const val BACK_CENTER = 2

        /**
         * Mezzo giro fra fronte e selfie, ed è un **interruttore**: lanciato una volta gira
         * dall'altra parte, rilanciato torna indietro. Misurato sulla camera.
         *
         * La camera non dice da che lato si trova: nessuna notifica letta finora lo riporta.
         * Lo stato lo tiene l'app, e resta una convinzione — se qualcuno gira la camera dal
         * suo schermo, l'app non se ne accorge.
         */
        const val SELFIE_TOGGLE = 3

        /**
         * Vai a un angolo assoluto: campo 5 `Angle { float roll = 1; pitch = 2; yaw = 3 }`, in
         * gradi rispetto all'impugnatura. La camera ci arriva da sola, alla sua velocità piena.
         */
        const val SET_ANGLE = 5

        /** Leggi l'angolo: la risposta è `GimbalControlResp { grf = 1; roll = 2; pitch = 3; yaw = 4 }`. */
        const val GET_ANGLE = 6
    }

    /**
     * Azione senza assi: il solo campo 1 di `GIMBAL_CONTROL`.
     *
     * [GimbalAction.BACK_CENTER] produce esattamente `08 02`, il payload osservato in cattura.
     */
    fun gimbalAction(action: Int): ByteArray {
        require(action in 0..127) { "Azione gimbal fuori intervallo: $action" }
        return ProtoWriter().int32(1, action).toByteArray()
    }

    /**
     * Porta il gimbal a [pitchDeg]/[yawDeg], nel sistema della camera: yaw positivo a destra,
     * pitch positivo in su, yaw in `-180..180`. Il roll resta a zero.
     *
     * Gli assi a zero non si scrivono, come fa la classe generata dell'app: pitch 10 e yaw 30
     * danno `08 05 2a 0a 15 00 00 20 41 1d 00 00 f0 41`, e lo zero-zero dà `08 05 2a 00`.
     */
    fun gimbalSetAngle(pitchDeg: Float, yawDeg: Float): ByteArray {
        require(yawDeg in -180f..180f) { "Yaw fuori da -180…180: $yawDeg" }
        return ProtoWriter()
            .int32(1, GimbalAction.SET_ANGLE)
            .message(5) {
                if (pitchDeg != 0f) float(2, pitchDeg)
                if (yawDeg != 0f) float(3, yawDeg)
            }
            .toByteArray()
    }

    /** `08 06`: chiede alla camera dove si trova il gimbal. */
    fun gimbalGetAngle(): ByteArray = gimbalAction(GimbalAction.GET_ANGLE)

    /** `SetAccessCameraFileState { AccessState state = 1 }`: `08 05` è «l'app è nel mirino». */
    fun accessCameraFileState(state: Int): ByteArray = ProtoWriter().int32(1, state).toByteArray()

    /** Lo stato che l'app ufficiale manda entrando nel mirino, e che sveglia il gimbal. */
    const val ACCESS_STATE_LIVE_VIEW = 5

    /**
     * Angolo letto dalla camera.
     *
     * [settled] è `grf == 0` nella risposta a GET_ANGLE: la testa è sul bersaglio. Mentre viaggia,
     * o se il bersaglio non è raggiungibile, la camera risponde 1. Alla SET_ANGLE risponde 1 con
     * la posa di partenza se accetta, e un corpo vuoto se rifiuta.
     */
    data class GimbalAngle(val grf: Int, val rollDeg: Float, val pitchDeg: Float, val yawDeg: Float) {
        val settled: Boolean get() = grf == 0
    }

    /**
     * Legge `GimbalControlResp`; null se nel corpo non c'è nessun angolo.
     *
     * Attenzione ai numeri di campo: qui pitch è il 3 e yaw il 4, uno in più che nella richiesta.
     * La camera scrive anche i campi a zero, ma un campo che manca vale zero lo stesso.
     */
    fun parseGimbalAngle(payload: ByteArray): GimbalAngle? {
        if (payload.isEmpty()) return null
        val reader = ProtoReader(payload)
        val fields = reader.fields()
        val hasAngle = fields.any { it.number in 2..4 && it is ProtoField.Fixed32 }
        if (!hasAngle) return null
        return GimbalAngle(
            grf = reader.intOrNull(1) ?: 0,
            rollDeg = reader.floatOrNull(2) ?: 0f,
            pitchDeg = reader.floatOrNull(3) ?: 0f,
            yawDeg = reader.floatOrNull(4) ?: 0f,
        )
    }

    /** Zero hardware del firmware: non è il centro della corsa, è lo zero del corpo camera. */
    fun gimbalBackCenter(): ByteArray = gimbalAction(GimbalAction.BACK_CENTER)

    /** Scrittura del livello hardware del gimbal: 1 lento, 2 medio, 3 veloce. */
    fun setGimbalSpeed(level: Int): ByteArray {
        require(level in 1..3) { "Livello gimbal non valido: $level" }
        return ProtoWriter()
            .int32(1, 0x55)
            .message(2) {
                message(0x55) { int32(2, level) }
            }
            .int32(3, 0x06)
            .toByteArray()
    }

    /** Aggiornamento del contesto foto usato dalla camera dopo la velocità del gimbal. */
    /**
     * `GetPhotographyOptions { repeated PhotographyOptionType option_types = 1; FunctionMode
     * function_mode = 2 }`.
     *
     * Le opzioni sono memorizzate per modalità: chiedere l'esposizione fotografica stando nel
     * `function_mode` del video restituisce quella del video, che è un'altra cosa.
     */
    fun getPhotographyOptions(optionTypes: List<Int>, functionMode: Int): ByteArray {
        val writer = ProtoWriter()
        optionTypes.forEach { writer.int32(1, it) }
        return writer.int32(2, functionMode).toByteArray()
    }

    fun refreshGimbalSpeed(): ByteArray =
        ProtoWriter()
            .int32(1, 0x63)
            .int32(2, 0x06)
            .toByteArray()

    /**
     * `GetFileList { MediaType media_type = 1; uint32 start = 2; uint32 limit = 3 }`
     *
     * La risposta è `GetFileListResp { repeated string uri = 1; uint32 total_count = 2 }`.
     * L'elenco arriva a pagine: il totale dichiarato serve a sapere quando fermarsi.
     */
    /** `SetFileExtra { string uri = 1; uint32 extra_type = 2; bytes data = 3 }`. */
    fun setFileExtra(uri: String, extraType: Int, data: ByteArray): ByteArray =
        ProtoWriter()
            .string(1, uri)
            .int32(2, extraType)
            .bytes(3, data)
            .toByteArray()

    /** `GetFileExtra { string uri = 1; uint32 extra_type = 2 }`. */
    fun getFileExtra(uri: String, extraType: Int): ByteArray =
        ProtoWriter()
            .string(1, uri)
            .int32(2, extraType)
            .toByteArray()

    fun getFileList(mediaType: Int, start: Int, limit: Int): ByteArray =
        ProtoWriter()
            .int32(1, mediaType)
            .int32(2, start)
            .int32(3, limit)
            .toByteArray()

    /** `GetMiniThumbnail { string uri = 1 }` — la miniatura di un file, per percorso completo. */
    fun getMiniThumbnail(uri: String): ByteArray = ProtoWriter().string(1, uri).toByteArray()

    /** `DeleteFiles { repeated string uri = 1 }` */
    fun deleteFiles(uris: List<String>): ByteArray {
        val writer = ProtoWriter()
        uris.forEach { writer.string(1, it) }
        return writer.toByteArray()
    }

    /** Campo di `GetOptions`/`SetOptions` che elenca i tipi di opzione richiesti. */
    const val FIELD_OPTION_TYPES = 1

    /** Campo di `GetOptionsResp` che contiene il messaggio `Options`. */
    const val FIELD_OPTIONS_VALUE = 2
}
