package io.github.aaron_gh.guestdroid;

/** Exact, case-sensitive EGL/GLES extension-list token matching. */
final class GpuExtensionCheck {
    private GpuExtensionCheck() {
    }

    static boolean hasExtension(String extensionList, String extensionName) {
        if (extensionList == null || extensionName == null || extensionName.length() == 0) {
            return false;
        }
        for (int i = 0; i < extensionName.length(); i++) {
            if (Character.isWhitespace(extensionName.charAt(i))) return false;
        }

        int from = 0;
        while (from < extensionList.length()) {
            int index = extensionList.indexOf(extensionName, from);
            if (index < 0) return false;
            int end = index + extensionName.length();
            boolean leftBoundary = index == 0
                    || Character.isWhitespace(extensionList.charAt(index - 1));
            boolean rightBoundary = end == extensionList.length()
                    || Character.isWhitespace(extensionList.charAt(end));
            if (leftBoundary && rightBoundary) return true;
            from = index + 1;
        }
        return false;
    }
}
