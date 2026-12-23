/*
 * Control administrator whitelist settings page (AUI Select2 multi-picker).
 * Untrusted user names, usernames, and keys are rendered via DOM textContent only, never HTML strings.
 * ES5 on purpose: Jira's resource minifier must be able to parse this file.
 */
(function () {
    "use strict";

    function parseJsonAttr(el, name, fallback) {
        var raw = el.getAttribute(name);
        if (!raw) {
            return fallback;
        }
        try {
            var parsed = JSON.parse(raw);
            return parsed !== null && parsed !== undefined ? parsed : fallback;
        } catch (e) {
            return fallback;
        }
    }

    function createTexts(root) {
        var map = parseJsonAttr(root, "data-i18n", {});
        return function (key, arg0) {
            var val = Object.prototype.hasOwnProperty.call(map, key) ? String(map[key]) : key;
            if (arg0 !== undefined) {
                val = val.replace(/\{0\}/g, String(arg0));
            }
            return val;
        };
    }

    function safeAvatarUrl(url) {
        if (typeof url !== "string" || !url) {
            return "";
        }
        if (url.indexOf("/") === 0 || url.indexOf("http://") === 0 || url.indexOf("https://") === 0) {
            return url;
        }
        return "";
    }

    function buildCandidateNode(item, text) {
        var wrap = document.createElement("span");
        wrap.className = item.valid === false ? "cs-user-item cs-user-invalid" : "cs-user-item";

        var avatar = safeAvatarUrl(item.avatarUrl);
        if (avatar) {
            var img = document.createElement("img");
            img.className = "cs-avatar";
            img.alt = "";
            img.width = 16;
            img.height = 16;
            img.src = avatar;
            wrap.appendChild(img);
        }

        var primaryText = item.displayName || item.username || text("control.settings.admins.unknown", item.key || "");
        var nameSpan = document.createElement("span");
        nameSpan.className = "cs-display-name";
        nameSpan.textContent = primaryText;
        wrap.appendChild(nameSpan);

        if (item.username && item.username !== primaryText) {
            var userSpan = document.createElement("span");
            userSpan.className = "cs-username";
            userSpan.textContent = " (" + item.username + ")";
            wrap.appendChild(userSpan);
        }

        if (item.valid === false) {
            var badge = document.createElement("span");
            badge.className = "aui-lozenge aui-lozenge-error cs-invalid-badge";
            badge.textContent = text("control.settings.admins.invalid");
            wrap.appendChild(badge);
        }

        return wrap;
    }

    function syncHiddenKeys(container, items) {
        while (container.firstChild) {
            container.removeChild(container.firstChild);
        }
        if (!items || !items.length) {
            return;
        }
        for (var i = 0; i < items.length; i++) {
            var item = items[i];
            if (!item || !item.key) {
                continue;
            }
            var input = document.createElement("input");
            input.type = "hidden";
            input.name = "keys";
            input.value = String(item.key);
            container.appendChild(input);
        }
    }

    function showError(errorBox, message) {
        if (!errorBox) {
            return;
        }
        while (errorBox.firstChild) {
            errorBox.removeChild(errorBox.firstChild);
        }
        if (!message) {
            errorBox.className = "aui-message aui-message-error cs-hidden";
            return;
        }
        var p = document.createElement("p");
        p.textContent = message;
        errorBox.appendChild(p);
        errorBox.className = "aui-message aui-message-error";
    }

    function buildScreenNode(item) {
        var wrap = document.createElement("span");
        wrap.className = "cs-screen-item";
        var nameSpan = document.createElement("span");
        nameSpan.className = "cs-screen-name";
        nameSpan.textContent = item && item.name ? String(item.name) : "";
        wrap.appendChild(nameSpan);
        if (item && item.id !== undefined && item.id !== null && item.id !== "") {
            var idSpan = document.createElement("span");
            idSpan.className = "cs-username";
            idSpan.textContent = " (ID " + String(item.id) + ")";
            wrap.appendChild(idSpan);
        }
        return wrap;
    }

    function initCommentScreen(root, text, searchUrl, $, select2Fn) {
        var section = document.getElementById("control-settings-comment-screen");
        var form = document.getElementById("control-comment-screen-form");
        if (!section || !form) {
            return;
        }
        var pickerEl = document.getElementById("control-comment-screen-picker");
        var valueInput = document.getElementById("control-comment-screen-value");
        var clearBtn = document.getElementById("control-comment-screen-clear");
        var errorBox = document.getElementById("control-comment-screen-error");
        var selectedScreen = parseJsonAttr(section, "data-screen-selected", null);

        function syncScreenValue(item) {
            if (valueInput) {
                valueInput.value = (item && item.id !== undefined && item.id !== null) ? String(item.id) : "";
            }
        }

        syncScreenValue(selectedScreen);

        if (pickerEl && select2Fn) {
            var $picker = $(pickerEl);
            var options = {
                multiple: false,
                allowClear: true,
                minimumInputLength: 0,
                placeholder: text("control.settings.commentScreen.placeholder"),
                id: function (item) {
                    return (item && item.id !== undefined && item.id !== null) ? String(item.id) : "";
                },
                initSelection: function (element, callback) {
                    if (selectedScreen && selectedScreen.id !== undefined && selectedScreen.id !== null) {
                        callback(selectedScreen);
                    }
                },
                ajax: {
                    url: searchUrl,
                    dataType: "json",
                    quietMillis: 250,
                    data: function (term) {
                        return { screenQuery: term || "" };
                    },
                    results: function (data) {
                        showError(errorBox, "");
                        var items = (data && Array.isArray(data.results)) ? data.results : [];
                        return { results: items };
                    },
                    transport: function (params) {
                        var req = $.ajax(params);
                        if (req && typeof req.fail === "function") {
                            req.fail(function (xhr) {
                                var code = xhr && xhr.status ? xhr.status : 0;
                                if (code !== 0) {
                                    showError(errorBox, text("control.settings.commentScreen.loadFailed", code));
                                }
                            });
                        }
                        return req;
                    }
                },
                formatResult: function (item) {
                    return buildScreenNode(item);
                },
                formatSelection: function (item) {
                    return buildScreenNode(item);
                },
                formatNoMatches: function () {
                    return text("control.settings.commentScreen.noMatches");
                },
                formatSearching: function () {
                    return text("control.settings.commentScreen.searching");
                }
            };

            $picker[select2Fn](options);
            var dataFn = ($.fn && typeof $.fn.select2 === "function") ? "select2" : select2Fn;
            if (selectedScreen && selectedScreen.id !== undefined && selectedScreen.id !== null) {
                $picker[dataFn]("data", selectedScreen);
            }

            $picker.on("change", function () {
                var current = $picker[dataFn]("data");
                syncScreenValue(current && !Array.isArray(current) ? current : null);
            });

            form.addEventListener("submit", function () {
                var current = $picker[dataFn]("data");
                syncScreenValue(current && !Array.isArray(current) ? current : null);
            });

            if (clearBtn) {
                clearBtn.addEventListener("click", function () {
                    $picker[dataFn]("data", null);
                    syncScreenValue(null);
                    form.submit();
                });
            }
        } else if (clearBtn) {
            clearBtn.addEventListener("click", function () {
                syncScreenValue(null);
                form.submit();
            });
        }
    }

    function init() {
        var root = document.getElementById("control-settings");
        if (!root) {
            return;
        }
        var text = createTexts(root);
        var searchUrl = root.getAttribute("data-search-url") || "";
        var $ = (window.AJS && window.AJS.$) ? window.AJS.$ : window.jQuery;
        var select2Fn = ($ && $.fn && typeof $.fn.auiSelect2 === "function")
            ? "auiSelect2"
            : (($ && $.fn && typeof $.fn.select2 === "function") ? "select2" : null);

        initCommentScreen(root, text, searchUrl, $, select2Fn);

        var form = document.getElementById("control-settings-form");
        if (!form) {
            return;
        }

        var selected = parseJsonAttr(root, "data-selected", []);
        if (!Array.isArray(selected)) {
            selected = [];
        }

        var enabledToggle = document.getElementById("control-settings-enabled-toggle");
        var enabledHidden = document.getElementById("control-settings-enabled-value");
        var pickerEl = document.getElementById("control-settings-admins");
        var keysContainer = document.getElementById("control-settings-keys-inputs");
        var errorBox = document.getElementById("control-settings-error");

        function syncEnabled() {
            if (enabledToggle && enabledHidden) {
                enabledHidden.value = enabledToggle.checked ? "true" : "false";
            }
        }

        if (enabledToggle) {
            enabledToggle.addEventListener("change", syncEnabled);
            syncEnabled();
        }

        syncHiddenKeys(keysContainer, selected);

        if (pickerEl && select2Fn) {
            var $picker = $(pickerEl);
            var options = {
                multiple: true,
                minimumInputLength: 0,
                placeholder: text("control.settings.admins.placeholder"),
                id: function (item) {
                    return item && item.key ? String(item.key) : "";
                },
                initSelection: function (element, callback) {
                    callback(selected);
                },
                ajax: {
                    url: searchUrl,
                    dataType: "json",
                    quietMillis: 250,
                    data: function (term) {
                        return { q: term || "" };
                    },
                    results: function (data) {
                        showError(errorBox, "");
                        var items = (data && Array.isArray(data.results)) ? data.results : [];
                        return { results: items };
                    },
                    transport: function (params) {
                        var req = $.ajax(params);
                        if (req && typeof req.fail === "function") {
                            req.fail(function (xhr) {
                                var code = xhr && xhr.status ? xhr.status : 0;
                                if (code !== 0) {
                                    showError(errorBox, text("control.settings.admins.loadFailed", code));
                                }
                            });
                        }
                        return req;
                    }
                },
                formatResult: function (item) {
                    return buildCandidateNode(item, text);
                },
                formatSelection: function (item) {
                    return buildCandidateNode(item, text);
                },
                formatNoMatches: function () {
                    return text("control.settings.admins.noMatches");
                },
                formatSearching: function () {
                    return text("control.settings.admins.searching");
                }
            };

            $picker[select2Fn](options);
            var dataFn = ($.fn && typeof $.fn.select2 === "function") ? "select2" : select2Fn;
            if (selected.length > 0) {
                $picker[dataFn]("data", selected);
            }

            $picker.on("change", function () {
                var current = $picker[dataFn]("data");
                syncHiddenKeys(keysContainer, Array.isArray(current) ? current : []);
            });

            form.addEventListener("submit", function () {
                syncEnabled();
                var current = $picker[dataFn]("data");
                syncHiddenKeys(keysContainer, Array.isArray(current) ? current : []);
            });
        } else {
            form.addEventListener("submit", function () {
                syncEnabled();
            });
        }
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", init);
    } else {
        init();
    }
}());
