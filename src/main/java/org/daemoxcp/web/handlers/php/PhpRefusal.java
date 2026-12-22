package org.daemoxcp.web.handlers.php;

/**
 * What a change of the PHP page refused or could not do, with the answer's status (PAGES-SHAPE.md): 400 a text or a
 * value refused, 404 a copy that is not there, 409 a PHP that does not allow it now, 500 the server could not write or
 * restart. Null from a writer means it was done.
 */
record PhpRefusal(int status, String text) {
    static PhpRefusal refused(String text) { return new PhpRefusal(400, text); }
    static PhpRefusal missing(String text) { return new PhpRefusal(404, text); }
    static PhpRefusal conflict(String text) { return new PhpRefusal(409, text); }
    static PhpRefusal failed(String text) { return new PhpRefusal(500, text); }

    @Override
    public String toString() { return status + " " + text; }
}
