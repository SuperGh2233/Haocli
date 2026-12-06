package com.haocli.tool.builtin;

import java.util.List;

record GrepMatch(String file, int lineNumber, List<ContextLine> context) {}
