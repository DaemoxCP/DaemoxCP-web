package org.daemoxcp.web.cloudflare;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A page of a Cloudflare list (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 354): taken only when it is one
 * that can be trusted, all of a list or a page that says how many follow. Until 18/12/2026 an answer without its
 * "result" was no record, and one without "result_info" a single page: part of a list taken for all of it.
 *
 * Runs anywhere: pure.
 */
public class CloudflareListTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static JSONObject page(int records, Object totalPages) {
        JSONArray result = new JSONArray();
        for (int i = 0; i < records; i++) result.put(new JSONObject().put("id", "r" + i));
        JSONObject body = new JSONObject().put("success", true).put("result", result);
        if (totalPages != null) body.put("result_info", new JSONObject().put("total_pages", totalPages));
        return body;
    }

    public static void main(String[] args) {
        System.out.println("== A page of a list ==");
        check("result_info says 3 pages: 3", CloudflareManager.pages(page(100, 3), 100) == 3);
        check("  0 pages (nothing there): 1, the empty page itself", CloudflareManager.pages(page(0, 0), 100) == 1);
        check("  no result_info, a page shorter than asked: the only one", CloudflareManager.pages(page(7, null), 100) == 1
                && CloudflareManager.pages(page(0, null), 50) == 1);
        check("  no result_info, a full page: not known whether more follow (-1), never 1",
                CloudflareManager.pages(page(100, null), 100) == -1 && CloudflareManager.pages(page(50, null), 50) == -1);
        check("  total_pages as text or below 0: as missing", CloudflareManager.pages(page(100, "3"), 100) == -1
                && CloudflareManager.pages(page(100, -1), 100) == -1 && CloudflareManager.pages(page(3, "x"), 100) == 1);
        check("no result array (missing, null, an object): not a list (-1), never no record",
                CloudflareManager.pages(new JSONObject().put("success", true), 100) == -1
                        && CloudflareManager.pages(new JSONObject().put("success", true).put("result", JSONObject.NULL), 100) == -1
                        && CloudflareManager.pages(new JSONObject().put("success", true).put("result", new JSONObject()), 100) == -1);
        check("its reason is one root lets through from the work part", CloudflareManager.KEYS.contains("server.cfw.notAList"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
