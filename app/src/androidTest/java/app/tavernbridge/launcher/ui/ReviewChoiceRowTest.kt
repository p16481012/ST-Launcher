package app.tavernbridge.launcher.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.tavernbridge.launcher.model.*
import org.junit.Rule
import org.junit.Test

class ReviewChoiceRowTest {
    @get:Rule val ui = createComposeRule()

    @Test fun versionLabelSelectsTheSameAccessibleRadioAsItsIndicator() {
        val v = PreviousVersion("b".repeat(40),42,"대상 버전")
        val state = PreviousVersionUiState(versions = PreviousVersionPage("a".repeat(40),"test","release",listOf(v)))
        ui.setContent { PreviousVersionDialog(state,true,{}, { _,_ -> error("unexpected write") },{}) }
        ui.onNodeWithText("닫기").assertIsDisplayed()
        ui.onNodeWithText("대상 버전").assertIsNotSelected().performClick().assertIsSelected()
        ui.onNodeWithText("변경 내용 확인").assertIsEnabled()
    }

    @Test fun restoreLabelTogglesItsCheckboxWithoutAllowingMissingProfiles() {
        val item = SelectiveRestoreItem(SelectiveRestoreKind.CHARACTER,"p/characters/a.png",200,false,"",false,true,"p","카드 A")
        val missing = item.copy(relativePath="q/characters/b.png", profileExists=false, profile="q", displayName="카드 B")
        val state = SelectiveRestoreUiState("example.zip",SelectiveRestorePage("rev","ins",listOf(item,missing),null,2))
        ui.setContent { SelectiveRestoreDialog(state,true,{}, {}, { _,_ -> error("unexpected write") },{}) }
        ui.onNodeWithText("카드 A").performScrollTo().assertIsOff().performClick().assertIsOn()
        ui.onNodeWithText("선택 내용 확인").assertIsEnabled()
        ui.onNodeWithText("카드 B").performScrollTo().assertIsNotEnabled()
    }
}
