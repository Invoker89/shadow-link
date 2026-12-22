package com.shadow.linknet

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.Switch
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatRadioButton
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.theme.MaterialComponentsViewInflater

/**
 * Раздувает разметку нашими видами вместо штатных, чтобы любой `setText` проходил
 * через перевод ([LinkNetLanguage.onSetText]).
 *
 * Подключён темой (`viewInflaterClass` в `Theme.Nova` и `Theme.Nova.Settings`), а
 * создаётся AppCompat отражением — отсюда правило `-keep` в `proguard-rules.pro`.
 * Наследуется от инфлейтера Material, а не AppCompat: тема приложения — Material
 * Components, и виды обязаны остаться теми же `MaterialButton`/`MaterialTextView`,
 * иначе поменялся бы их вид.
 *
 * `EditText` не подменяется: введённый текст не переводится никогда, а подсказку
 * переводит обход дерева.
 */
class LinkNetViewInflater : MaterialComponentsViewInflater() {

    override fun createTextView(context: Context, attrs: AttributeSet?): AppCompatTextView =
        LinkNetTextView(context, attrs)

    override fun createButton(context: Context, attrs: AttributeSet): AppCompatButton =
        LinkNetButton(context, attrs)

    override fun createRadioButton(context: Context, attrs: AttributeSet?): AppCompatRadioButton =
        LinkNetRadioButton(context, attrs)

    override fun createCheckBox(context: Context, attrs: AttributeSet?): AppCompatCheckBox =
        LinkNetCheckBox(context, attrs)

    override fun createView(context: Context?, name: String?, attrs: AttributeSet?): View? = when (name) {
        null -> null
        "Switch" -> context?.let { LinkNetSwitch(it, attrs) }
        "androidx.appcompat.widget.SwitchCompat" -> context?.let { LinkNetSwitchCompat(it, attrs) }
        "androidx.appcompat.widget.AppCompatTextView" -> context?.let { LinkNetAppCompatTextView(it, attrs) }
        else -> null
    }
}

class LinkNetTextView(context: Context, attrs: AttributeSet?) :
    MaterialTextView(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}

class LinkNetAppCompatTextView(context: Context, attrs: AttributeSet?) :
    AppCompatTextView(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}

class LinkNetButton(context: Context, attrs: AttributeSet?) :
    MaterialButton(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}

class LinkNetRadioButton(context: Context, attrs: AttributeSet?) :
    MaterialRadioButton(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}

class LinkNetCheckBox(context: Context, attrs: AttributeSet?) :
    MaterialCheckBox(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}

@Suppress("DEPRECATION")
class LinkNetSwitch(context: Context, attrs: AttributeSet?) :
    Switch(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}

class LinkNetSwitchCompat(context: Context, attrs: AttributeSet?) :
    SwitchCompat(context, attrs), LinkNetLanguage.LocalizedText {
    override fun setText(text: CharSequence?, type: BufferType?) = LinkNetLanguage.onSetText(this, text, type)
    override fun setTextDirect(text: CharSequence?, type: BufferType?) = super.setText(text, type)
}
