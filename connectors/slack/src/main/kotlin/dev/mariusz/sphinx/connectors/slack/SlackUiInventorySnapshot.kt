package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Page
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Extracts only allowlisted structural metadata from the current visible DOM.
 *
 * For semantic navigation tabs/treeitems and known message-action controls,
 * accessible labels/title/visible text are inspected only to emit bounded categories
 * (for example `threads`, `threads-candidate` or `send-message`). Raw labels and
 * visible text are never serialized. Message bodies, form values, storage, cookies
 * and network data are not exported or inspected.
 */
internal object SlackUiInventorySnapshot {
    private val json = Json { ignoreUnknownKeys = true }

    fun capture(page: Page, workspaceId: String): JsonObject {
        require(workspaceId.matches(Regex("^T[A-Z0-9]{6,20}$"))) { "Invalid workspace ID" }
        val serialized = page.evaluate(SNAPSHOT_SCRIPT, workspaceId) as? String
            ?: error("Browser did not return a structural snapshot")
        return json.parseToJsonElement(serialized).jsonObject
    }

    private val SNAPSHOT_SCRIPT = """
        (workspaceId) => {
          const visible = (element) => {
            const rect = element.getBoundingClientRect();
            const style = window.getComputedStyle(element);
            return rect.width > 0 && rect.height > 0 &&
              style.visibility !== 'hidden' && style.display !== 'none';
          };
          const roleFor = (element) => {
            const explicit = element.getAttribute('role');
            const allowedRoles = [
              'alert','alertdialog','application','article','banner','button','cell',
              'checkbox','columnheader','combobox','complementary','contentinfo',
              'definition','dialog','directory','document','feed','figure','form',
              'grid','gridcell','group','heading','img','link','list','listbox',
              'listitem','log','main','marquee','math','menu','menubar','menuitem',
              'menuitemcheckbox','menuitemradio','meter','navigation','none',
              'note','option','presentation','progressbar','radio','radiogroup',
              'region','row','rowgroup','rowheader','scrollbar','search','searchbox',
              'separator','slider','spinbutton','status','switch','tab','table',
              'tablist','tabpanel','term','textbox','timer','toolbar','tooltip','tree',
              'treegrid','treeitem'
            ];
            if (explicit) return allowedRoles.includes(explicit) ? explicit : null;
            const tag = element.tagName.toLowerCase();
            if (tag === 'button') return 'button';
            if (tag === 'a') return 'link';
            if (tag === 'nav') return 'navigation';
            if (tag === 'main') return 'main';
            if (tag === 'aside') return 'complementary';
            if (tag === 'textarea') return 'textbox';
            if (tag === 'select') return 'combobox';
            if (tag === 'input') {
              const type = (element.getAttribute('type') || 'text').toLowerCase();
              if (['button','submit','reset'].includes(type)) return 'button';
              if (type === 'checkbox') return 'checkbox';
              if (type === 'radio') return 'radio';
              return 'textbox';
            }
            return null;
          };
          const threadsNavigationLabelKind = (raw) => {
            if (!raw) return null;
            const value = raw.trim().toLowerCase().replace(/\s+/g, ' ');
            if (/^threads(?:\s+\(?[0-9]+\)?)?(?:\s+(?:new|unread))?$/.test(value)) return 'threads';
            if (/\bthreads\b/.test(value)) return 'threads-candidate';
            return null;
          };
          const labelKind = (raw) => {
            if (!raw) return null;
            const value = raw.trim().toLowerCase().replace(/\s+/g, ' ');
            const exact = {
              'search': 'search',
              'channels': 'channels',
              'direct messages': 'direct-messages',
              'threads': 'threads',
              'notifications': 'notifications',
              'close': 'close',
              'close menu': 'close-menu',
              'open menu': 'open-menu',
              'reply in thread': 'reply-in-thread',
              'add reaction': 'add-reaction',
              'message composer': 'message-composer',
              'send': 'send-message',
              'send message': 'send-message',
              'send now': 'send-message',
              'view channel details': 'view-channel-details',
              'browse channels': 'browse-channels',
              'new message': 'new-message',
              'more actions': 'more-actions',
              'main menu': 'main-menu'
            };
            if (exact[value]) return exact[value];
            if (value.includes('more actions')) return 'more-actions';
            if (value.includes('reply in thread')) return 'reply-in-thread';
            if (value.includes('add reaction')) return 'add-reaction';
            if (value.includes('reaction')) return 'reaction-control';
            if (value.includes('attachment') || value.includes('attach file') || value.includes('file')) return 'attachment-control';
            if (value.includes('mention')) return 'mention-control';
            if (/^[0-9]+ replies?$/.test(value)) return 'thread-replies-control';
            if (value.includes('notifications')) return 'notifications';
            return 'redacted';
          };
          const safeStructuralToken = (value) => {
            if (!value || value.length > 64 || !/^[A-Za-z][A-Za-z0-9_-]*$/.test(value)) return null;
            const normalized = value.toLowerCase();
            const structuralWords = new Set([
              'workspace','sidebar','channel','conversation','message','thread','search',
              'notification','list','item','button','input','composer','header','panel',
              'dialog','modal','toolbar','menu','nav','content','scroll','container',
              'member','user','mention','attachment','reaction','unread','history',
              'row','section','tab','link','icon','avatar','virtual','view','listbox',
              'badge','pane','root','reply','replies','group','direct','dm','field',
              'sender','author','name','timestamp','date','time','permalink',
              'file','reaction','emoji','attachment','broadcast','count','download','metadata','send','submit'
            ]);
            const parts = normalized.split(/[-_]/);
            return parts.length <= 5 && parts.every(part => structuralWords.has(part)) ? value : null;
          };
          const safeComputedColor = (value) =>
            /^rgba?\(\s*\d{1,3}\s*,\s*\d{1,3}\s*,\s*\d{1,3}(?:\s*,\s*(?:0|1|0?\.\d+))?\s*\)$/.test(value)
              ? value
              : null;
          const enumAttribute = (element, name, allowed) => {
            const value = element.getAttribute(name);
            return allowed.includes(value) ? value : null;
          };
          const allowedHrefPath = (element) => {
            const raw = element.getAttribute('href');
            if (!raw) return null;
            try {
              const url = new URL(raw, window.location.href);
              if (url.protocol !== 'https:' || !/(^|\.)slack\.com$/i.test(url.hostname)) return null;
              const match = url.pathname.match(/^\/client\/(T[A-Z0-9]{6,20})\/([CDG][A-Z0-9]{4,30})(?:\/.*)?$/);
              if (!match || match[1] !== workspaceId) return null;
              // Keep only canonical workspace/conversation identity; drop all trailing route data.
              return '/client/' + match[1] + '/' + match[2];
            } catch (_) {
              return null;
            }
          };
          const attributeNameAllowed = (name) =>
            name.length <= 64 &&
            /^(?:id|href|datetime|role|type|tabindex|contenteditable|data-[a-z0-9_-]+|aria-[a-z0-9_-]+)$/.test(name);

          // Emoji aliases are safe to retain only at the two UI locations needed
          // to identify reaction chips and picker entries. Never export emoji values
          // from message-body images, composer/toolbars or arbitrary data-name attrs.
          const safeEmojiAlias = (rawValue) => {
            if (!rawValue || rawValue.length > 66) return null;
            const value = rawValue.trim().replace(/^:|:$/g, '').toLowerCase();
            return /^[a-z0-9_+-]{1,64}$/.test(value) ? value : null;
          };

          // Preserve only opaque, deterministic references needed to inspect the
          // reaction-trigger <-> picker ARIA ownership graph. Never emit raw DOM IDs.
          const hashDomReferenceToken = (rawValue) => {
            if (!rawValue || rawValue.length > 128 || !/^[A-Za-z0-9_.:-]+$/.test(rawValue)) return null;
            let hash = 14695981039346656037n;
            for (let index = 0; index < rawValue.length; index += 1) {
              hash ^= BigInt(rawValue.charCodeAt(index));
              hash = BigInt.asUintN(64, hash * 1099511628211n);
            }
            return 'domref-' + hash.toString(16).padStart(16, '0');
          };
          const safeDomReferenceList = (rawValue) => {
            if (!rawValue || rawValue.length > 512) return null;
            const values = rawValue.trim().split(/\\s+/);
            if (values.length < 1 || values.length > 16) return null;
            const tokens = values.map(hashDomReferenceToken);
            return tokens.every(Boolean) ? tokens.join(' ') : null;
          };
          const isReactionAddControlOwner = (element) => {
            if (!element.closest('[data-qa="message_container"]')) return false;
            const isTrigger = (candidate) =>
              candidate.tagName.toLowerCase() === 'button' &&
              labelKind(candidate.getAttribute('aria-label')) === 'add-reaction';
            if (isTrigger(element)) return true;
            return Array.from(element.querySelectorAll('button')).filter(isTrigger).length === 1;
          };
          const isReactionPickerReferenceElement = (element) => {
            const dialog = element.closest('[role="dialog"]');
            if (dialog && dialog.querySelector('button[data-qa="emoji_group_tab_search"]')) return true;
            const presentation = element.closest('[role="presentation"]');
            if (presentation && presentation.querySelector('button[role="gridcell"][data-qa="emoji_list_item"]')) return true;
            return element.getAttribute('role') === 'grid' && element.hasAttribute('aria-owns');
          };
          const isReactionChipEmojiImage = (element) => {
            const button = element.parentElement;
            return element.tagName.toLowerCase() === 'img' &&
              element.getAttribute('data-qa') === 'emoji' &&
              button && button.tagName.toLowerCase() === 'button' &&
              button.hasAttribute('aria-pressed') &&
              button.closest('[data-qa="message_container"]') !== null;
          };
          const isPickerEmojiEntry = (element) =>
            element.tagName.toLowerCase() === 'button' &&
            element.getAttribute('role') === 'gridcell' &&
            element.getAttribute('data-qa') === 'emoji_list_item';

          const safeIdentityAttributeValue = (element, name, rawValue) => {
            if (!rawValue || rawValue.length > 128) return null;
            const value = rawValue.trim();
            if (name === 'data-stringify-emoji' && isReactionChipEmojiImage(element)) {
              return safeEmojiAlias(value);
            }
            if (name === 'data-name' && isPickerEmojiEntry(element)) {
              return safeEmojiAlias(value);
            }
            if (name === 'id' && isReactionPickerReferenceElement(element)) {
              return hashDomReferenceToken(value);
            }
            if (name === 'aria-owns' &&
                (isReactionAddControlOwner(element) || isReactionPickerReferenceElement(element))) {
              return safeDomReferenceList(value);
            }
            const slackId = /^[TCDFGUW][A-Z0-9]{6,30}$/.test(value);
            const userId = /^U[A-Z0-9]{6,30}$/.test(value);
            const messageTimestamp = /^p?\d{10,20}(?:\.\d{1,9})?$/.test(value);
            const isoTimestamp =
              /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/.test(value) &&
              Number.isFinite(Date.parse(value));
            const enumAttributeValues = {
              'data-qa-channel-sidebar-channel-type': new Set([
                'channel','public_channel','private_channel','im','mpim','direct_message','group_dm'
              ]),
              'data-stringify-type': new Set([
                'user','broadcast','channel','emoji','special','file','mrkdwn','link'
              ])
            };
            const enumValues = enumAttributeValues[name];
            if (enumValues && enumValues.has(value.toLowerCase())) return value.toLowerCase();
            if (name === 'data-message-sender') return userId ? value : null;

            if (name === 'datetime') return isoTimestamp ? value : null;
            if (name === 'href') {
              try {
                const url = new URL(value, window.location.href);
                if (url.protocol !== 'https:' || !/(^|\.)slack\.com$/i.test(url.hostname)) return null;
                const conversation = url.pathname.match(
                  /^\/client\/(T[A-Z0-9]{6,20})\/([CDG][A-Z0-9]{4,30})(?:\/.*)?$/
                );
                if (conversation && conversation[1] === workspaceId) {
                  return '/client/' + conversation[1] + '/' + conversation[2];
                }
                const permalink = url.pathname.match(
                  /^\/archives\/([CDG][A-Z0-9]{4,30})\/(p\d{10,20})$/
                );
                if (permalink) return '/archives/' + permalink[1] + '/' + permalink[2];
                return null;
              } catch (_) {
                return null;
              }
            }
            const identityAttribute =
              name === 'id' ||
              (name.startsWith('data-') && /(?:^|[-_])(?:id|ts|timestamp|time|key)(?:$|[-_])/.test(name));
            const boundedCountAttribute =
              name.startsWith('data-') &&
              /(?:reaction|reply|replies|count)/.test(name) &&
              /^\d{1,4}$/.test(value);
            if (boundedCountAttribute) return value;
            if (!identityAttribute) return null;
            return slackId || messageTimestamp ? value : null;
          };

          const unreadDetected = (element) => {
            let current = element;
            for (let depth = 0; current && depth < 5; depth += 1, current = current.parentElement) {
              const marker = [
                current.getAttribute('aria-label') || '',
                current.getAttribute('data-qa') || '',
                current.getAttribute('data-testid') || '',
                typeof current.className === 'string' ? current.className : ''
              ].join(' ').toLowerCase();
              if (/(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/.test(marker)) return true;
            }
            return false;
          };

          const routeMatch = window.location.pathname.match(/^\/client\/(T[A-Z0-9]{6,20})(?:\/([CDG][A-Z0-9]{4,30}))?/);
          const safeRoutePath = routeMatch && routeMatch[1] === workspaceId
            ? '/client/' + routeMatch[1] + (routeMatch[2] ? '/' + routeMatch[2] : '')
            : '/client/' + workspaceId;

          const all = Array.from(document.querySelectorAll('body *')).filter(visible).slice(0, 1800);
          const indexByElement = new Map(all.map((element, index) => [element, index]));
          const nodes = all.map((element, index) => {
            const tag = element.tagName.toLowerCase();
            const computedStyle = window.getComputedStyle(element);
            const parsedFontWeight = Number.parseInt(computedStyle.fontWeight, 10);
            const fontWeight = Number.isInteger(parsedFontWeight) &&
              parsedFontWeight >= 100 && parsedFontWeight <= 900
              ? parsedFontWeight
              : null;
            const classes = typeof element.className === 'string'
              ? element.className.split(/\s+/).map(safeStructuralToken).filter(Boolean).slice(0, 8)
              : [];
            const label = element.getAttribute('aria-label');
            const role = roleFor(element);
            const isNavigationItem = role === 'tab' || role === 'treeitem';
            // Only emit a bounded category for semantic navigation labels. Never
            // serialize aria-label/title/innerText values or other element text.
            const navigationAriaLabelKind = isNavigationItem ? threadsNavigationLabelKind(label) : null;
            const navigationTitleKind = isNavigationItem
              ? threadsNavigationLabelKind(element.getAttribute('title'))
              : null;
            const navigationTextKind = isNavigationItem
              ? threadsNavigationLabelKind(element.innerText)
              : null;
            const hrefPath = tag === 'a' ? allowedHrefPath(element) : null;
            const attributeNames = Array.from(element.attributes)
              .map(attribute => attribute.name.toLowerCase())
              .filter(attributeNameAllowed)
              .sort();
            const safeAttributes = {};
            for (const attribute of Array.from(element.attributes)) {
              const name = attribute.name.toLowerCase();
              if (!attributeNameAllowed(name)) continue;
              const safeValue = safeIdentityAttributeValue(element, name, attribute.value);
              if (safeValue !== null) safeAttributes[name] = safeValue;
            }
            const attrs = {
              dataQa: safeStructuralToken(element.getAttribute('data-qa')),
              testId: safeStructuralToken(element.getAttribute('data-testid')),
              attributeNames,
              safeAttributes,
              ariaLabelKind: labelKind(label),
              // Boolean only: retain marker presence without serializing its raw label/class.
              // This is reconnaissance evidence, not a READ/UNREAD classification.
              unreadMarkerDetected: unreadDetected(element),
              navigationAriaLabelKind,
              navigationTitleKind,
              navigationTextKind,
              visualStyle: {
                fontWeight,
                color: safeComputedColor(computedStyle.color),
                backgroundColor: safeComputedColor(computedStyle.backgroundColor)
              },
              ariaExpanded: enumAttribute(element, 'aria-expanded', ['true','false']),
              ariaHasPopup: enumAttribute(element, 'aria-haspopup', ['true','false','menu','listbox','tree','grid','dialog']),
              ariaCurrent: enumAttribute(element, 'aria-current', ['true','false','page','step','location','date','time']),
              ariaSelected: enumAttribute(element, 'aria-selected', ['true','false']),
              ariaPressed: enumAttribute(element, 'aria-pressed', ['true','false','mixed']),
              ariaHidden: enumAttribute(element, 'aria-hidden', ['true','false']),
              ariaLive: enumAttribute(element, 'aria-live', ['off','polite','assertive']),
              hrefPath: hrefPath,
              inputType: ['input','button'].includes(tag) && ['text','password','email','search','button','submit','reset','checkbox','radio','file','hidden','number','range','url','tel','date','time'].includes((element.getAttribute('type') || 'text').toLowerCase()) ? (element.getAttribute('type') || 'text').toLowerCase() : null,
              tabIndex: Number.isFinite(element.tabIndex) ? element.tabIndex : null,
              disabled: Boolean(element.disabled),
              contentEditable: Boolean(element.isContentEditable),
              childCount: element.children.length
            };
            const parent = indexByElement.get(element.parentElement);
            return {
              index,
              parentIndex: parent === undefined ? null : parent,
              tag,
              role,
              classes,
              ...attrs
            };
          });

          const conversationLinks = [];
          const unique = new Set();
          for (const anchor of Array.from(document.querySelectorAll('a[href]'))) {
            if (!visible(anchor)) continue;
            const path = allowedHrefPath(anchor);
            if (!path || unique.has(path)) continue;
            const match = path.match(/^\/client\/T[A-Z0-9]+\/([CDG][A-Z0-9]+)/);
            if (!match) continue;
            unique.add(path);
            const id = match[1];
            conversationLinks.push({
              path,
              id,
              kind: id.startsWith('C') ? 'channel' : (id.startsWith('G') ? 'group-dm' : 'direct-message'),
              unreadDetected: unreadDetected(anchor),
              current: anchor.getAttribute('aria-current') === 'page'
            });
            if (conversationLinks.length >= 80) break;
          }

          const scrollContainers = all
            .map((element, index) => ({
              index,
              clientHeight: element.clientHeight,
              scrollHeight: element.scrollHeight,
              scrollTop: Math.round(element.scrollTop),
              scrollTopMax: Math.max(0, Math.round(element.scrollHeight - element.clientHeight)),
              scrollWidth: element.scrollWidth,
              clientWidth: element.clientWidth
            }))
            .filter(item => item.scrollHeight > item.clientHeight + 24 || item.scrollWidth > item.clientWidth + 24)
            .slice(0, 30);

          return JSON.stringify({
            schemaVersion: 7,
            routePath: safeRoutePath,
            titlePresent: Boolean(document.title),
            visibleNodeCount: nodes.length,
            nodes,
            conversationLinks,
            scrollContainers
          });
        }
    """.trimIndent()
}
