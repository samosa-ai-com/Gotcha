package com.gotcha.ui

import com.gotcha.agent.MessageKind
import com.gotcha.agent.UiMessage
import org.junit.Assert.assertEquals
import org.junit.Test

/** The name an image is saved and shared under never comes from the message text. */
class ImageFileNameTest {

    @Test
    fun `a user-sent image with a long multi-line prompt gets a short safe name`() {
        val prompt = "Make this look like a postcard / with the sky warmer\n" + "and more contrast. ".repeat(40)
        val message = UiMessage(id = 42, kind = MessageKind.USER, text = prompt, imageBase64 = "AAAA")

        assertEquals("image-42.jpg", imageFileName(message))
    }

    @Test
    fun `a generated image keeps its file's name`() {
        val message = UiMessage(
            id = 7,
            kind = MessageKind.TOOL,
            text = "bike.png",
            imageBase64 = "AAAA",
            imagePath = "/storage/emulated/0/Gotcha/chat-1/bike.png"
        )

        assertEquals("bike.png", imageFileName(message))
    }
}
