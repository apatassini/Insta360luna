package it.persoft.lunaultra

import it.persoft.lunaultra.gimbal.cameraYawFromPan
import it.persoft.lunaultra.gimbal.panFromCameraYaw
import it.persoft.lunaultra.protocol.Hex
import it.persoft.lunaultra.protocol.LunaMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Il gimbal a gradi: GIMBAL_ACTION_SET_ANGLE (5) e GET_ANGLE (6) di `GIMBAL_CONTROL`.
 *
 * I byte di riferimento sono quelli pubblicati da `erik-sutton95/OpenInstaCine` e ricontrollati
 * a mano: la richiesta porta pitch nel campo 2 e yaw nel 3 di `Angle`, la risposta pitch nel 3
 * e yaw nel 4. Un campo scambiato non dà errore: dà un gimbal che va da un'altra parte.
 */
class GimbalAbsoluteAngleTest {

    private fun hex(bytes: ByteArray) = Hex.encode(bytes).replace(" ", "").lowercase()

    @Test
    fun `le azioni di posizione hanno i numeri dello schema dell'app`() {
        assertEquals(5, LunaMessages.GimbalAction.SET_ANGLE)
        assertEquals(6, LunaMessages.GimbalAction.GET_ANGLE)
        assertEquals("0806", hex(LunaMessages.gimbalGetAngle()))
    }

    @Test
    fun `vai a pitch 10 e yaw 30 e il corpo pubblicato`() {
        assertEquals(
            "08052a0a15000020411d0000f041",
            hex(LunaMessages.gimbalSetAngle(pitchDeg = 10f, yawDeg = 30f)),
        )
    }

    @Test
    fun `gli assi a zero non si scrivono`() {
        assertEquals("08052a051d0000a040", hex(LunaMessages.gimbalSetAngle(pitchDeg = 0f, yawDeg = 5f)))
        assertEquals("08052a00", hex(LunaMessages.gimbalSetAngle(pitchDeg = 0f, yawDeg = 0f)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `uno yaw oltre 180 non parte nemmeno`() {
        LunaMessages.gimbalSetAngle(0f, 200f)
    }

    /** Risposta reale: la camera scrive anche i campi a zero (`08 00`, roll `15 00000000`). */
    @Test
    fun `la risposta reale si legge con pitch nel campo 3 e yaw nel 4`() {
        val reply = Hex.decodeOrNull("080015000000001da57100c125738a04c0")!!
        val angle = LunaMessages.parseGimbalAngle(reply)!!
        assertTrue(angle.settled)
        assertEquals(0f, angle.rollDeg, 0.001f)
        assertEquals(-8.03f, angle.pitchDeg, 0.01f)
        assertEquals(-2.07f, angle.yawDeg, 0.01f)
    }

    @Test
    fun `in viaggio la camera risponde grf 1`() {
        val reply = Hex.decodeOrNull("0801" + "1d" + "0000a040" + "25" + "0000f041")!!
        val angle = LunaMessages.parseGimbalAngle(reply)!!
        assertFalse(angle.settled)
        assertEquals(5f, angle.pitchDeg, 0.001f)
        assertEquals(30f, angle.yawDeg, 0.001f)
    }

    /** I firmware vecchi rispondono `200` vuoto a qualunque azione: vuol dire «non lo so». */
    @Test
    fun `un corpo vuoto o senza angoli non e una posizione`() {
        assertNull(LunaMessages.parseGimbalAngle(ByteArray(0)))
        assertNull(LunaMessages.parseGimbalAngle(Hex.decodeOrNull("0801")!!))
    }

    /**
     * La camera dà lo yaw in ±180°, l'app conta il pan da -57° a +235° in un pezzo solo: il
     * taglio sta nel buco meccanico, attorno a -92°, dove il gimbal non può stare.
     */
    @Test
    fun `lo yaw della camera diventa il pan dell'app senza salti nella corsa`() {
        assertEquals(0f, panFromCameraYaw(0f), 0.001f)
        assertEquals(-57f, panFromCameraYaw(-57f), 0.001f)
        assertEquals(180f, panFromCameraYaw(180f), 0.001f)
        assertEquals(200f, panFromCameraYaw(-160f), 0.001f)
        assertEquals(234.6f, panFromCameraYaw(-125.4f), 0.001f)
    }

    @Test
    fun `il pan dell'app torna yaw della camera entro 180`() {
        assertEquals(30f, cameraYawFromPan(30f), 0.001f)
        assertEquals(-57f, cameraYawFromPan(-57f), 0.001f)
        assertEquals(-160f, cameraYawFromPan(200f), 0.001f)
        assertEquals(-125f, cameraYawFromPan(235f), 0.001f)
        assertEquals(180f, cameraYawFromPan(180f), 0.001f)
    }

    @Test
    fun `andata e ritorno su tutta la corsa del pan`() {
        var pan = -57f
        while (pan <= 235f) {
            assertEquals(pan, panFromCameraYaw(cameraYawFromPan(pan)), 0.001f)
            pan += 0.5f
        }
    }
}
