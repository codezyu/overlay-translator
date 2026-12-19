package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class VoiceDisplayTest {
    val base = PersonalVoice("personal-a","访谈嘉宾张先生",VoiceType.M,"视频","role",false,3.0)
    val deep = base.copy(id="personal-b",owner="role:deep",name=base.name+" · 增强版")

    @Test fun groupVariantsWithoutChangingBindings() {
        val versions = listOf(base,deep,base.copy(id="personal-c",owner="video2"))
        assertEquals(deep,VoiceDisplay.groups(versions,null).single().first())
        assertEquals(base,VoiceDisplay.groups(versions,base.id).single().first())
        assertEquals(3,VoiceDisplay.groups(versions,null).single().size)
        assertEquals(2,VoiceDisplay.groups(versions.map { it.copy(name="主持人") },null).size)
        assertEquals(3,VoiceDisplay.groups(versions.map { it.copy(owner="") },null).size)
        assertEquals("访谈嘉宾张先生  ◆ 增强  ★ 收藏  ● 使用中",VoiceDisplay.title(deep.copy(favorite=true),true))
    }

    @Test fun fallbackStaysLocalAndCannotLoop() {
        val selected = RoleVoice(deep.id,0)
        val standard = VoicePackCatalog.packs
        val choices = standard+deep.pack()+base.pack()
        assertEquals(selected,backupVoice(selected,emptySet(),VoiceType.M,choices,true))
        val alternative = backupVoice(selected,setOf(deep.id),VoiceType.M,choices,false)!!
        assertEquals(VoiceType.M,standard.first { it.id==alternative.packId }.voiceType())
        assertNull(backupVoice(selected,standard.map { it.id }.toSet(),null,choices,false))
    }
}
