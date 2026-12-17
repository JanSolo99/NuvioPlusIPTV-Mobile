package com.nuvio.app.features.sharing
import android.content.Context
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.After
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[35])
class SharingPreferencesAndroidTest {
 @After fun reset() {SharingPolicy.install(null) {true}}
 @Test fun scalarReadsAndWritesUseSharedStorageUntilTheFirstProfileLeaves() {
  val owner="native:nuvio_theme_settings";val field=SharingCatalog.fields.first {it.owner==owner && it.key=="selected_theme"}
  val prefs=RuntimeEnvironment.getApplication().getSharedPreferences("scalar-sharing-test",Context.MODE_PRIVATE)
  prefs.edit().clear().putString("selected_theme_1","dark").putString("selected_theme_2","light").putString("selected_theme_all","blue").commit()
  val all=SharingRules().withScope(field,1,SharingScope.ALL_PROFILES)
  SharingPolicy.install(all.encode()) {true}
  val wrapped=SharingPreferences(owner,prefs)
  assertEquals("blue",wrapped.getString("selected_theme_2",null))
  wrapped.edit().putString("selected_theme_1","red").commit()
  assertEquals("red",prefs.getString("selected_theme_all",null));assertEquals("dark",prefs.getString("selected_theme_1",null))
  prefs.edit().putString("selected_theme_1","red").commit()
  SharingPolicy.install(all.withScope(field,1,SharingScope.THIS_PROFILE).encode()) {true}
  wrapped.edit().putString("selected_theme_1","green").commit()
  assertEquals("green",wrapped.getString("selected_theme_1",null));assertEquals("red",wrapped.getString("selected_theme_2",null))
 }
 @Test fun jsonSharingRoutesOneOptionAndKeepsOtherProfileValues() {
  val ctx=RuntimeEnvironment.getApplication();val raw=ctx.getSharedPreferences("sharing-test",Context.MODE_PRIVATE);raw.edit().clear().commit()
  val owner="native:nuvio_poster_card_style";val key="poster_card_style_payload"
  val field=SharingCatalog.fields.first {it.owner==owner && it.path==listOf("widthDp")}
  fun payload(width:Int,height:Int)=buildJsonObject {put("widthDp",width);put("heightDp",height)}.toString()
  raw.edit().putString(key+"_1",payload(90,200)).putString(key+"_all",payload(100,200)).putString(key+"_2",payload(120,250)).commit()
  SharingPolicy.install(SharingRules().withScope(field,2,SharingScope.ALL_PROFILES).encode()) {true}
  val wrapped=SharingPreferences(owner,raw)
  val visible=Json.parseToJsonElement(wrapped.getString(key+"_2",null)!!).jsonObject
  assertEquals(JsonPrimitive(100),visible["widthDp"]);assertEquals(JsonPrimitive(250),visible["heightDp"])
  assertTrue(wrapped.edit().putString(key+"_2",payload(150,300)).commit())
  val common=Json.parseToJsonElement(raw.getString(key+"_all",null)!!).jsonObject
  val own=Json.parseToJsonElement(raw.getString(key+"_2",null)!!).jsonObject
  assertEquals(JsonPrimitive(150),common["widthDp"]);assertEquals(JsonPrimitive(200),common["heightDp"])
  assertEquals(JsonPrimitive(120),own["widthDp"]);assertEquals(JsonPrimitive(300),own["heightDp"])
 }
 @Test fun firstProfileMayLeaveTheSharedJsonGroup() {
  val ctx=RuntimeEnvironment.getApplication();val raw=ctx.getSharedPreferences("sharing-detach-test",Context.MODE_PRIVATE);raw.edit().clear().commit()
  val owner="native:nuvio_poster_card_style";val key="poster_card_style_payload"
  val field=SharingCatalog.fields.first {it.owner==owner && it.path==listOf("widthDp")}
  fun payload(width:Int)=buildJsonObject {put("widthDp",width);put("heightDp",200)}.toString()
  raw.edit().putString(key+"_all",payload(150)).putString(key+"_1",payload(150)).putString(key+"_2",payload(80)).commit()
  val rules=SharingRules().withScope(field,1,SharingScope.ALL_PROFILES).withScope(field,1,SharingScope.THIS_PROFILE)
  SharingPolicy.install(rules.encode()) {true}
  val wrapped=SharingPreferences(owner,raw)
  wrapped.edit().putString(key+"_1",payload(100)).commit()
  assertEquals(JsonPrimitive(100),Json.parseToJsonElement(wrapped.getString(key+"_1",null)!!).jsonObject["widthDp"])
  assertEquals(JsonPrimitive(150),Json.parseToJsonElement(wrapped.getString(key+"_2",null)!!).jsonObject["widthDp"])
 }
 @Test fun malformedBridgeCannotChangeBooleanPreferenceType() {
  val field=SharingCatalog.fields.first {it.canBridge && it.valueType=="b" && it.path.isEmpty()}
  SharingPolicy.install(SharingRules().withSync(field,1,true).encode()) {true}
  val incoming=SharingTransfer.entry(field,1,SharingValue.encode("not a boolean"))
  try {SharingTransfer.incoming(SharingTransfer.wire(field,1),incoming);fail("Accepted a string for a boolean setting")}
  catch(expected:IllegalArgumentException) {}
 }
}
