package com.toxicbakery.app.bison.common.theme

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SystemBarThemeStackTest {

    @Test
    fun anEmptyStackGivesTheDefaultValue() {
        assertTrue(SystemBarThemeStack().isDark)
        assertTrue(SystemBarThemeStack(defaultIsDark = true).isDark)
        assertFalse(SystemBarThemeStack(defaultIsDark = false).isDark)
    }

    @Test
    fun oneEntryGivesItsValue() {
        val stack = SystemBarThemeStack(defaultIsDark = true)
        stack.add(SystemBarThemeStack.Entry(isDark = false))
        assertFalse(stack.isDark)
    }

    @Test
    fun theLastEntryWins() {
        val stack = SystemBarThemeStack()
        stack.add(SystemBarThemeStack.Entry(isDark = true))
        stack.add(SystemBarThemeStack.Entry(isDark = true))
        stack.add(SystemBarThemeStack.Entry(isDark = false))
        assertFalse(stack.isDark)
    }

    @Test
    fun aRemovedLastEntryGivesTheEntryBeforeIt() {
        val stack = SystemBarThemeStack()
        val appTheme = SystemBarThemeStack.Entry(isDark = true)
        val screenTheme = SystemBarThemeStack.Entry(isDark = false)
        stack.add(appTheme)
        stack.add(screenTheme)
        stack.remove(screenTheme)
        assertTrue(stack.isDark)
        stack.remove(appTheme)
        assertTrue(stack.isDark)
    }

    @Test
    fun aRemovedEarlierEntryDoesNotChangeTheValue() {
        val stack = SystemBarThemeStack()
        val appTheme = SystemBarThemeStack.Entry(isDark = true)
        val screenTheme = SystemBarThemeStack.Entry(isDark = false)
        stack.add(appTheme)
        stack.add(screenTheme)
        stack.remove(appTheme)
        assertFalse(stack.isDark)
    }

    @Test
    fun aChangedLastEntryChangesTheValue() {
        val stack = SystemBarThemeStack()
        val appTheme = SystemBarThemeStack.Entry(isDark = true)
        stack.add(appTheme)
        appTheme.isDark = false
        assertFalse(stack.isDark)
    }

    @Test
    fun aChangedEarlierEntryKeepsItsPosition() {
        val stack = SystemBarThemeStack()
        val appTheme = SystemBarThemeStack.Entry(isDark = true)
        val screenTheme = SystemBarThemeStack.Entry(isDark = true)
        stack.add(appTheme)
        stack.add(screenTheme)
        appTheme.isDark = false
        assertTrue(stack.isDark)
    }

    @Test
    fun anEntryWithTheSameValueIsADifferentEntry() {
        val stack = SystemBarThemeStack(defaultIsDark = false)
        val first = SystemBarThemeStack.Entry(isDark = true)
        val second = SystemBarThemeStack.Entry(isDark = true)
        stack.add(first)
        stack.add(second)
        stack.remove(first)
        assertTrue(stack.isDark)
        stack.remove(second)
        assertFalse(stack.isDark)
    }

    @Test
    fun aSecondAddOfAnEntryKeepsItsPosition() {
        val stack = SystemBarThemeStack()
        val appTheme = SystemBarThemeStack.Entry(isDark = false)
        val screenTheme = SystemBarThemeStack.Entry(isDark = true)
        stack.add(appTheme)
        stack.add(screenTheme)
        stack.add(appTheme)
        assertTrue(stack.isDark)
        stack.remove(appTheme)
        stack.remove(screenTheme)
        assertTrue(stack.isDark)
    }
}
