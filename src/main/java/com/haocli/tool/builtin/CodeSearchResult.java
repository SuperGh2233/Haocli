package com.haocli.tool.builtin;

import java.util.List;

record CodeSearchResult(
        String engine,
        List<GrepMatch> matches,
        boolean partial,
        String partialReason
) {}
