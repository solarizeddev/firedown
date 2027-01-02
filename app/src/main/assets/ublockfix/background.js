"use strict";

browser.ublockFix.result()
    .then((result) => browser.runtime.sendNativeMessage("ublockfix", result))
    .catch(() => {});
