package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Page
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Extracts only allowlisted structural metadata from the current visible DOM.
 * No textContent, innerText, input value, storage, cookie or network API is read.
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
              'view channel details': 'view-channel-details',
              'browse channels': 'browse-channels',
              'new message': 'new-message',
              'more actions': 'more-actions',
              'main menu': 'main-menu'
            };
            if (exact[value]) return exact[value];
            if (value.includes('more actions')) return 'more-actions';
            if (value.includes('reply in thread')) return 'reply-in-thread';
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
              'badge','pane','root','reply','replies','group','direct','dm','field'
            ]);
            const parts = normalized.split(/[-_]/);
            return parts.length <= 5 && parts.every(part => structuralWords.has(part)) ? value : null;
          };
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
            const classes = typeof element.className === 'string'
              ? element.className.split(/\s+/).map(safeStructuralToken).filter(Boolean).slice(0, 8)
              : [];
            const label = element.getAttribute('aria-label');
            const hrefPath = tag === 'a' ? allowedHrefPath(element) : null;
            const attrs = {
              dataQa: safeStructuralToken(element.getAttribute('data-qa')),
              testId: safeStructuralToken(element.getAttribute('data-testid')),
              ariaLabelKind: labelKind(label),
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
              role: roleFor(element),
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
            schemaVersion: 1,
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
