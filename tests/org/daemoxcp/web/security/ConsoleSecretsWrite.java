package org.daemoxcp.web.security;

/**
 * A process of root's that writes one secret, as the console's menu does, for tests/separation-service-test.sh: run from
 * the panel's folder, it must leave config/ as the separation wants it and rewrite the web part's secrets file.
 *
 *   java -cp "tests:daemoxcp-web.jar" org.daemoxcp.web.security.ConsoleSecretsWrite <value of smtp_password, "" to remove>
 */
public class ConsoleSecretsWrite {
    public static void main(String[] args) {
        PanelSecrets.set(PanelSecrets.SMTP_PASSWORD, args.length > 0 ? args[0] : "");
        System.out.println("written");
    }
}
