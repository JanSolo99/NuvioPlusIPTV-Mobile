package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DlnaProtocolTest {
    @Test
    fun searchRequestIsAnSsdpDiscover() {
        val request = DlnaProtocol.searchRequest(DlnaProtocol.MEDIA_RENDERER)
        assertTrue(request.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue("MAN: \"ssdp:discover\"\r\n" in request)
        assertTrue("ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" in request)
        assertTrue(request.endsWith("\r\n\r\n"))
    }

    @Test
    fun readsTheLocationOfASearchResponse() {
        val response = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLocation: http://192.168.1.50:49152/description.xml\r\n" +
            "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nUSN: uuid:abc::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
        val parsed = assertNotNull(DlnaProtocol.parseSsdpResponse(response))
        assertEquals("http://192.168.1.50:49152/description.xml", parsed.location)
        assertEquals("uuid:abc::urn:schemas-upnp-org:device:MediaRenderer:1", parsed.usn)
        assertNull(DlnaProtocol.parseSsdpResponse("HTTP/1.1 200 OK\r\nST: x\r\n\r\n"))
    }

    private val description = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>Living Room TV &amp; Sound</friendlyName>
            <manufacturer>Samsung</manufacturer>
            <modelName>QE55</modelName>
            <UDN>uuid:1234</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>/rc/control</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                <controlURL>upnp/control/AVTransport1</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    @Test
    fun readsARendererDescription() {
        val renderer = assertNotNull(DlnaProtocol.parseDescription(description, "http://192.168.1.50:9197/dmr/desc.xml"))
        assertEquals("Living Room TV & Sound", renderer.friendlyName)
        assertEquals("uuid:1234", renderer.udn)
        assertEquals("Samsung", renderer.manufacturer)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", renderer.avTransportType)
        assertEquals("http://192.168.1.50:9197/dmr/upnp/control/AVTransport1", renderer.avTransportControlUrl)
    }

    @Test
    fun deviceWithoutAvTransportIsSkipped() {
        val serverOnly = description.replace("AVTransport", "ContentDirectory")
        assertNull(DlnaProtocol.parseDescription(serverOnly, "http://192.168.1.50/desc.xml"))
    }

    @Test
    fun resolvesControlAddresses() {
        assertEquals("http://h:1/ctl", DlnaProtocol.resolveUrl("http://h:1/a/desc.xml", "/ctl"))
        assertEquals("http://h:1/a/ctl", DlnaProtocol.resolveUrl("http://h:1/a/desc.xml", "ctl"))
        assertEquals("http://h:1/ctl", DlnaProtocol.resolveUrl("http://h:1", "ctl"))
        assertEquals("http://other/ctl", DlnaProtocol.resolveUrl("http://h:1/a/desc.xml", "http://other/ctl"))
    }

    @Test
    fun setUriEscapesTheAddressAndMetadata() {
        val media = CastMedia(url = "http://a/b.mp4?x=1&y=2", title = "Tom & Jerry", posterUrl = "http://a/p.jpg")
        val call = DlnaProtocol.setAvTransportUri(DlnaProtocol.AV_TRANSPORT, media)
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"", call.soapAction)
        assertTrue("<CurrentURI>http://a/b.mp4?x=1&amp;y=2</CurrentURI>" in call.body)
        // The DIDL is XML inside XML, so the address in it is escaped twice.
        assertTrue("&lt;dc:title&gt;Tom &amp;amp; Jerry&lt;/dc:title&gt;" in call.body)
        assertTrue("http-get:*:video/mp4:*" in call.body)
        assertTrue("http://a/b.mp4?x=1&amp;amp;y=2" in call.body)
        val didl = DlnaProtocol.unescapeXml(assertNotNull(DlnaProtocol.tag(call.body, "CurrentURIMetaData")))
        assertTrue(didl.startsWith("<DIDL-Lite"))
    }

    @Test
    fun formatsAndReadsUpnpTimes() {
        assertEquals("0:00:00", DlnaProtocol.formatTime(-5))
        assertEquals("1:02:03", DlnaProtocol.formatTime(3_723_400))
        assertEquals(3_723_000L, DlnaProtocol.parseTime("1:02:03"))
        assertEquals(3_723_500L, DlnaProtocol.parseTime("01:02:03.5"))
        assertNull(DlnaProtocol.parseTime("NOT_IMPLEMENTED"))
        assertNull(DlnaProtocol.parseTime(null))
    }

    @Test
    fun readsPositionAndTransportState() {
        val position = DlnaProtocol.parsePositionInfo(
            "<s:Envelope><s:Body><u:GetPositionInfoResponse><Track>1</Track><TrackDuration>0:45:00</TrackDuration>" +
                "<RelTime>0:10:30</RelTime></u:GetPositionInfoResponse></s:Body></s:Envelope>",
        )
        assertEquals(630_000L, position.positionMs)
        assertEquals(2_700_000L, position.durationMs)
        assertNull(DlnaProtocol.parsePositionInfo("<TrackDuration>0:00:00</TrackDuration>").durationMs)
        assertEquals(
            "PAUSED_PLAYBACK",
            DlnaProtocol.parseTransportState("<u:GetTransportInfoResponse><CurrentTransportState>PAUSED_PLAYBACK</CurrentTransportState></u:GetTransportInfoResponse>"),
        )
    }
}
