package com.bitlockerdroid.cli

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class BldTest {
    private fun envelope(value: String) =
        "Result: Bundle[{json_base64=${Base64.getUrlEncoder().encodeToString(value.toByteArray())}}]"

    @Test fun helpRunsWithoutStartingTheProvider() {
        assertTrue(Bld.execute(listOf("help")) { _, _ -> error("unexpected provider call") }.contains("bench run"))
    }

    @Test fun noImplicitWriteOrReinterpretationOfTargets() {
        val id = "usb://12:3/0#abc"
        Bld.execute(listOf("bench", "run", id, "--warmup", "0", "--samples", "1")) { command, extras ->
            assertEquals("bench.run", command)
            assertEquals(listOf("target_base64:s:" + Base64.getUrlEncoder().encodeToString(id.toByteArray()),
                "warmup:i:0", "samples:i:1"), extras)
            JSONObject()
        }
    }

    @Test fun invalidArgumentsNeverReachProvider() {
        listOf("device.scan", "volume close", "device eject x y", "bench run x --write --write",
            "bench run x --profile bad", "bench run x --samples 0", "bench run x --seed -1",
            "bench run x --warmup 9", "bench crypto --rounds 1048577", "config set mode off",
            "config set hardware-sha root", "config set mode root extra", "bench cancel", "status --write"
        ).forEach { input ->
            assertThrows(input, IllegalArgumentException::class.java) {
                Bld.execute(input.split(" ")) { _, _ -> error("unexpected provider call") }
            }
        }
    }

    @Test fun configAndCryptoAreTyped() {
        Bld.execute(listOf("config", "set", "hardware-aes", "on")) { command, args ->
            assertEquals("config.set", command)
            assertEquals(listOf("key:s:hardware-aes", "value:s:on"), args)
            JSONObject()
        }
        Bld.execute(listOf("bench", "crypto", "--rounds", "16")) { command, args ->
            assertEquals("bench.crypto", command)
            assertEquals(listOf("rounds:i:16"), args)
            JSONObject()
        }
    }

    @Test fun decodesUtf8AndPreservesProviderErrorCodes() {
        assertEquals("卷", Bld.decode(envelope("""{"ok":true,"data":{"label":"卷"}}""")).getString("label"))
        val e = assertThrows(IllegalStateException::class.java) {
            Bld.decode(envelope("""{"ok":false,"error":{"code":"CAPABILITY_REQUIRED"}}"""))
        }
        assertTrue(e.message!!.contains("CAPABILITY_REQUIRED"))
        assertThrows(IllegalStateException::class.java) { Bld.decode("Result: Bundle[{json_base64=!}]") }
    }

    @Test fun joinsLogPagesByUtf16OffsetAndRejectsSnapshotChanges() {
        fun page(args: List<String>, id: String): JSONObject {
            val first = args.size == 1
            if (!first) assertEquals(listOf("offset:i:3", "snapshot_id:s:first"), args)
            return JSONObject().put("snapshot_id", if (first) "first" else id)
                .put("text", if (first) "卷📁" else "end")
                .put("next_offset", if (first) 3 else JSONObject.NULL)
        }
        val command = listOf("log", "export")
        assertEquals("卷📁end", Bld.execute(command) { _, args -> page(args, "first") })
        assertThrows(IllegalStateException::class.java) {
            Bld.execute(command) { _, args -> page(args, "second") }
        }
    }
}
