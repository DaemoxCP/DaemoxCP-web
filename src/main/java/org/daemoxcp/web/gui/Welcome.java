package org.daemoxcp.web.gui;

import com.googlecode.lanterna.gui2.WindowBasedTextGUI;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogBuilder;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton;

public class Welcome {
    private String title;
    private String message;
    private MessageDialogButton[] buttons;

    public Welcome(String title, String message, MessageDialogButton... buttons) {
        this.title = title;
        this.message = message;
        this.buttons = buttons.length > 0 ? buttons : new MessageDialogButton[]{MessageDialogButton.OK};
    }

    /** How wide a window's text goes before it wraps: the menu asks for a terminal of 160 columns. */
    static final int WIDTH = 100;

    /**
     * The text wrapped at {@code width} columns, between words, its own line breaks kept: Lanterna's message window
     * does not wrap, and a long sentence was cut at the terminal's edge (measured on a clean install: the emergency
     * code's instructions). A word longer than the width is left whole. Pure.
     */
    static String wrap(String text, int width) {
        StringBuilder out = new StringBuilder();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            int col = 0;
            for (String w : lines[i].split(" ", -1)) {
                if (col > 0 && col + 1 + w.length() > width) {
                    out.append('\n');
                    col = 0;
                } else if (col > 0) {
                    out.append(' ');
                    col++;
                }
                out.append(w);
                col += w.length();
            }
        }
        return out.toString();
    }

    public MessageDialogButton show(WindowBasedTextGUI textGUI) {
        MessageDialogBuilder builder = new MessageDialogBuilder()
                .setTitle(title)
                .setText(wrap(message, WIDTH));

        for (MessageDialogButton button : buttons) {
            builder.addButton(button);
        }

        return builder.build().showDialog(textGUI);
    }

}
