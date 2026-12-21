package org.hirn3.app;

/** One thing shared by another app: a link, a text, a picture or a document (copied into the app's own folder),
 *  or "finish", the last step of a find that was sent in several parts.
 *  The fields after the first ones change only on the main thread. */
final class Part {
    static final String LINK = "link", TEXT = "text", PICTURE = "picture", DOC = "doc", FINISH = "finish";

    final String kind, value, name, type;                       // value: the address, the text, the path of the copy, or (finish) nothing
    String owner = "";                                           // a fingerprint of who was signed in when it was shared
    String group;                                                // the key of the find it is part of, or null for a find of its own
    String pick = "";                                            // shared together with others: the question "one find or each its own" is open
    int tries;
    long next;
    boolean fresh;                                               // shared just now: the person waits for an answer

    Part(String kind, String value, String name, String type) {
        this.kind = kind; this.value = value; this.name = name; this.type = type;
    }

    Part(String kind, String value, String name) { this(kind, value, name, null); }

    boolean isFile() { return kind.equals(PICTURE) || kind.equals(DOC); }
}
