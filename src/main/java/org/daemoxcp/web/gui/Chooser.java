package org.daemoxcp.web.gui;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.*;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton;
import org.daemoxcp.web.i18n.I18n;

import java.io.IOException;
import java.util.Arrays;

public class Chooser {
    private Window window;
    private MultiWindowTextGUI gui;
    public int option = -1;  // Initialized to -1 to indicate that no option has been selected
    /**
     * The entry chosen last: the menu is drawn again after every action, and it opens on that entry instead of the
     * first one (before, after every window the cursor went back to option 1, 24/11/2026).
     */
    private static int lastIndex = 0;
    private ActionListBox list;
    /** The two lines above the entries, replaced in the tests. */
    static volatile java.util.function.Supplier<String> nextStep = org.daemoxcp.web.system.InstallCheck::nextStep;
    static volatile java.util.function.Supplier<String> workPartReason = org.daemoxcp.web.system.WorkPart::menuReason;

    public Chooser() {
        this.window = new BasicWindow(I18n.tr("console.menu.title", java.util.Map.of("product", org.daemoxcp.web.system.Product.NAME,
                "version", org.daemoxcp.web.system.PanelInfo.build().label())));
    }

    public void run(MultiWindowTextGUI gui) throws IOException {
        this.gui = gui;
        chooser(gui);
    }

    private boolean confirmAction(String title, String message) {
        // Cancel first = pre-selected; the console's message window, which wraps its text.
        return new Welcome(title, message, MessageDialogButton.Cancel, MessageDialogButton.OK).show(gui) == MessageDialogButton.OK;
    }

    public void chooser(MultiWindowTextGUI gui) {
        Panel mainPanel = new Panel();
        mainPanel.setLayoutManager(new GridLayout(1).setLeftMarginSize(1).setRightMarginSize(1));

        Panel selectionPanel = new Panel();
        selectionPanel.setLayoutManager(new LinearLayout(Direction.VERTICAL));
        // The running panel's work part, when it could not start (ROOT-REDUCTION.md decision 3 (a)): its pages say so,
        // and so does this menu, with the reason.
        int width = Welcome.width(gui.getScreen().getTerminalSize().getColumns());
        String workPart = workPartReason.get();
        if (workPart != null)
            selectionPanel.addComponent(new Label(fewLines(Welcome.wrap(I18n.tr("console.menu.workPartDown", java.util.Map.of("reason", workPart)), width))));
        // Where the installation has got to: the first of the README's steps that is not done yet. Not under the warning,
        // which comes first: with both, on 80 x 24 the last entries of the menu went out of the screen.
        String next = workPart != null ? "" : nextStep.get();
        if (!next.isEmpty()) {
            Label step = new Label(Welcome.wrap(next, width));
            step.addStyle(com.googlecode.lanterna.SGR.BOLD);
            selectionPanel.addComponent(step);
        }
        selectionPanel.addComponent(new Label(I18n.tr("console.menu.choose")));

        ActionListBox actionListBox = new ActionListBox();
        this.list = actionListBox;

        actionListBox.addItem(I18n.tr("console.menu.timezone"), () -> {
            if (confirmAction(I18n.tr("console.menu.confirmTitle"), I18n.tr("console.menu.timezoneConfirm"))) {
                setOptionAndClose(6);
            }
        });

        // Opening the form changes nothing: the form asks before saving.
        actionListBox.addItem(I18n.tr("console.menu.panelData"), () -> setOptionAndClose(1));

        // One question per action: the installations of Nginx and MySQL ask theirs in Main, with what they
        // overwrite or delete, No first. Before, this window asked first and then Main asked again (24/11/2026).
        actionListBox.addItem(I18n.tr("console.menu.nginx"), () -> setOptionAndClose(3));

        actionListBox.addItem(I18n.tr("console.menu.mysql"), () -> setOptionAndClose(2));

        actionListBox.addItem(I18n.tr("console.menu.kafka"), () -> {
            if (confirmAction(I18n.tr("console.installTitle"), I18n.tr("console.menu.kafkaConfirm"))) {
                setOptionAndClose(7);
            }
        });

        actionListBox.addItem(I18n.tr("console.menu.rootPassword"), () -> {
            if (confirmAction(I18n.tr("console.menu.confirmTitle"), I18n.tr("console.menu.rootPasswordConfirm"))) {
                setOptionAndClose(5);
            }
        });

        // The emergency access code, for when passkey and email are not enough: it is generated
        // only from here (or with --access-code), that is, by whoever has access to the server.
        actionListBox.addItem(I18n.tr("console.menu.accessCode"), () -> setOptionAndClose(8));

        actionListBox.addItem(I18n.tr("console.menu.start"), () -> {
            if (confirmAction(I18n.tr("console.menu.confirmTitle"), I18n.tr("console.menu.startConfirm"))) {
                setOptionAndClose(4);
            }
        });

        // It only reads: no question first.
        actionListBox.addItem(I18n.tr("console.menu.check"), () -> setOptionAndClose(9));

        actionListBox.setLayoutData(GridLayout.createLayoutData(
                GridLayout.Alignment.FILL,
                GridLayout.Alignment.CENTER,
                true,
                false,
                1,
                1));

        if (lastIndex > 0 && lastIndex < actionListBox.getItemCount()) actionListBox.setSelectedIndex(lastIndex);
        selectionPanel.addComponent(actionListBox);

        mainPanel.addComponent(selectionPanel.withBorder(Borders.singleLine(I18n.tr("console.menu.options"))));
        mainPanel.addComponent(new EmptySpace(TerminalSize.ONE));

        Button exitButton = new Button(I18n.tr("console.exit"), () -> setOptionAndClose(0));
        exitButton.setLayoutData(GridLayout.createLayoutData(
                GridLayout.Alignment.CENTER,
                GridLayout.Alignment.CENTER,
                false,
                false,
                1,
                1));
        mainPanel.addComponent(exitButton);

        this.window.setComponent(Panels.vertical(
                mainPanel.withBorder(Borders.doubleLine()),
                new EmptySpace(new TerminalSize(0, 1))
        ));

        window.setHints(Arrays.asList(Window.Hint.CENTERED, Window.Hint.EXPANDED, Window.Hint.FULL_SCREEN));

        gui.addWindowAndWait(this.window);
    }

    /** At most four lines, so that the entries stay on an 80 x 24 terminal: the rest of a longer reason is in the log. */
    static String fewLines(String text) {
        String[] lines = text.split("\n");
        if (lines.length <= 4) return text;
        String last = lines[3];
        return lines[0] + "\n" + lines[1] + "\n" + lines[2] + "\n" + last.substring(0, Math.max(0, last.length() - 4)) + " ...";
    }

    private void setOptionAndClose(int option) {
        if (list != null && list.getSelectedIndex() >= 0) lastIndex = list.getSelectedIndex();
        this.option = option;
        this.window.close();
    }
}
