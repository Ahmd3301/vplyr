package com.vplyr.download.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DashDownloadTest {

    @Test fun parsesTemplateManifest() {
        val xml = """
        <MPD type="static" mediaPresentationDuration="PT0H1M0S">
         <Period>
          <AdaptationSet mimeType="video/mp4" contentType="video">
           <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" cenc:default_KID="00112233-4455-6677-8899-aabbccddeeff"/>
           <SegmentTemplate initialization="init-${'$'}RepresentationID${'$'}.mp4" media="seg-${'$'}RepresentationID${'$'}-${'$'}Number%04d${'$'}.m4s" startNumber="1" timescale="1" duration="4"/>
           <Representation id="v1" bandwidth="800000" width="640" height="360" codecs="avc1.4d401f"/>
           <Representation id="v2" bandwidth="2400000" width="1280" height="720" codecs="avc1.640028"/>
          </AdaptationSet>
          <AdaptationSet mimeType="audio/mp4" contentType="audio" lang="ara">
           <SegmentTemplate initialization="ainit.mp4" media="aseg-${'$'}Number${'$'}.m4s" startNumber="1" timescale="1" duration="4"/>
           <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2">
            <AudioChannelConfiguration value="2"/>
           </Representation>
          </AdaptationSet>
          <AdaptationSet mimeType="text/vtt" contentType="text" lang="ara">
           <SegmentTemplate media="sub-${'$'}Number${'$'}.vtt" startNumber="1" timescale="1" duration="60"/>
           <Representation id="s1" bandwidth="1000" codecs="wvtt"/>
          </AdaptationSet>
         </Period>
        </MPD>""".trimIndent()
        val m = MpdParser.parse(xml, "https://cdn.example.com/path/manifest.mpd")
        assertEquals(2, m.video.size)
        assertEquals("v2", m.video[0].id) // best first
        assertEquals(15, m.video[0].segmentUrls.size)
        assertEquals("https://cdn.example.com/path/seg-v2-0001.m4s", m.video[0].segmentUrls[0])
        assertEquals("https://cdn.example.com/path/init-v2.mp4", m.video[0].initUrl)
        assertEquals(1, m.audio.size)
        assertEquals("ara", m.audio[0].lang)
        assertEquals(1, m.subtitles.size)
        assertEquals("00112233445566778899aabbccddeeff", m.defaultKidHex)
    }

    @Test fun parsesTimeline() {
        val xml = """
        <MPD type="static" mediaPresentationDuration="PT30S"><Period>
        <AdaptationSet mimeType="video/mp4"><SegmentTemplate initialization="i.mp4"
          media="s-${'$'}Time${'$'}.m4s" timescale="1000" startNumber="5">
          <SegmentTimeline><S t="0" d="4000" r="2"/><S d="2000"/></SegmentTimeline>
        </SegmentTemplate>
        <Representation id="v" bandwidth="1000" width="320" height="180" codecs="avc1"/></AdaptationSet>
        </Period></MPD>""".trimIndent()
        val m = MpdParser.parse(xml, "https://x.example.com/m.mpd")
        assertEquals(listOf("https://x.example.com/s-0.m4s", "https://x.example.com/s-4000.m4s",
            "https://x.example.com/s-8000.m4s", "https://x.example.com/s-12000.m4s"),
            m.video[0].segmentUrls)
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        return byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(),
            (size shr 8).toByte(), size.toByte()) + type.toByteArray() + payload
    }
    private fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(),
        (v shr 8).toByte(), v.toByte())

    @Test fun decryptsCencSegmentAndStripsSenc() {
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(8) { (it + 1).toByte() }
        // Sample: 4-byte NAL length + NAL header + payload; subsample clear=5
        val plain = u32(20) + byteArrayOf(0x65) + ByteArray(19) { 0x41 }
        val iv16 = ByteArray(16); iv.copyInto(iv16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv16))
        val encrypted = plain.copyOf()
        cipher.update(plain, 5, plain.size - 5).copyInto(encrypted, 5)

        val sencPayload = u32(0x00000002) + u32(1) + iv +
            byteArrayOf(0, 1) + byteArrayOf(0, 5) + u32((plain.size - 5).toLong())
        // trun: flags data-offset|sample-size, count 1, offset placeholder, size
        val trunPayload = u32(0x000201) + u32(1) + u32(0) + u32(plain.size.toLong())
        val traf = box("traf", box("trun", trunPayload) + box("senc", sencPayload))
        val moofSize = 8 + traf.size
        val dataOffset = moofSize + 8
        // patch trun data-offset: moof(8)+traf(8)+trun header(8)+flags(4)+count(4)
        val patchedTraf = traf.copyOf()
        u32(dataOffset.toLong()).copyInto(patchedTraf, 8 + 8 + 8)
        val seg = box("moof", patchedTraf) + box("mdat", encrypted)

        val info = CencDecryptor.InitInfo(null, "cenc", 8, 1, 9, null)
        val out = CencDecryptor.decryptSegment(seg, key, info)
        assertTrue(CencDecryptor.looksLikeVideoSample(out))
        val mdatAt = out.size - plain.size
        assertTrue(plain.contentEquals(out.copyOfRange(mdatAt, out.size)))
        assertTrue(!String(out, Charsets.ISO_8859_1).contains("senc"))
    }
}
