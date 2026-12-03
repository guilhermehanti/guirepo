package com.brflixtv
import com.guirepo.tv.LiveTvSupport
import org.junit.Assert.*
import org.junit.Test
import java.net.URL
class LiveTvSupportTest {
 @Test fun legacyPlayersAndAliases() {
  for(host in listOf("ww0.embedtv.cc","embedtv.my","delna76eiyecm.cloudfront.net")) {
   assertTrue(LiveTvSupport.isEmbed("https://$host/combate"))
   assertEquals("https://w1.ebtv.lat/combate",LiveTvSupport.normalizeEmbed("https://$host/combate"))
  }
  assertTrue(LiveTvSupport.isEmbed("https://hash.ebtv.lat/hbo"))
  assertFalse(LiveTvSupport.isEmbed("https://embedtv.my.fake.example/hbo"))
  assertFalse(LiveTvSupport.isEmbed("https://w1.ebtv.lat/live.m3u8"))
 }
 @Test fun masterRetainsRenewableOrigin() {
  val original="http://apontaaimeupatrao.lat:80/live/1/2/3.m3u8"
  assertTrue(LiveTvSupport.renewableBrFlix(original))
  assertFalse(LiveTvSupport.renewableBrFlix("https://other.example/live.m3u8"))
  val proxy=URL(LiveTvSupport.brFlixPlaylist(original))
  assertEquals("brflix.online",proxy.host)
  assertEquals("/api/stream-proxy",proxy.path)
  assertEquals(original,java.net.URLDecoder.decode(proxy.query.substringAfter("url="),"UTF-8"))
 }
 @Test fun matchMetadataIncludesBothTeams() {
  val events=BRFlixParser.parseAgendaEvents("""{"data":[{"id":"e/test","slug":"test","title":"A x B","status":"live","home_logo":"https://a.example/a.png","away_logo":"https://a.example/b.png","home_team":"A","away_team":"B"}]}""")
  assertEquals("https://a.example/a.png",events.single().homeLogo)
  assertEquals("https://a.example/b.png",events.single().awayLogo)
 }
}
