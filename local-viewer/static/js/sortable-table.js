/* Sortable tables: click a column's header to sort the table by it.

   <table class="data-table" data-sort-table="recordings">       the name its sort is kept under
     <th class="num" data-sort="num" data-sort-default="descending">Began</th>   the table's own order
     <th data-sort="text">Recording</th>                       a header without data-sort does not sort
     <td class="num" data-sort-value="1791349020">Oct 13 19:37</td>   a cell's value when its text is not

   A header sorts ascending, then descending, then back to the table's own order (the order the
   page wrote the rows in); the header of the table's own order turns it upside down and back.
   Only the sorted column shows an arrow. Rows without a value (empty text or data-sort-value="")
   stay last in both directions, and ties keep the table's own order. The sort is kept in
   localStorage under "sort.<name>". */
(function () {
    'use strict';
    const STORAGE_PREFIX = 'sort.';
    const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });

    function enhance(table) {
        const name = table.dataset.sortTable;
        const headers = Array.from(table.tHead.rows[0].cells);
        const body = table.tBodies[0];
        // Rows that are not one cell per column (a "nothing found" row) stay last.
        const ownOrder = Array.from(body.rows);
        const rows = ownOrder.filter((row) => row.cells.length === headers.length);
        const others = ownOrder.filter((row) => row.cells.length !== headers.length);
        const keyOf = (th) => th.textContent.trim();
        const home = headers.find((th) => th.dataset.sortDefault);
        const homeSort = home ? { key: keyOf(home), direction: home.dataset.sortDefault } : null;

        headers.forEach(function (th) {
            if (!th.dataset.sort) {
                return;
            }
            const title = th.textContent.trim();
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'sort-button';
            button.dataset.sortKey = title;
            button.title = `Sort by ${title.toLowerCase()}`;
            const indicator = document.createElement('span');
            indicator.className = 'sort-indicator';
            indicator.setAttribute('aria-hidden', 'true');
            // Numeric headers put the arrow first so the title's right edge lines up with the values.
            const label = document.createTextNode(title);
            button.append(...(th.classList.contains('num') ? [indicator, label] : [label, indicator]));
            th.replaceChildren(button);
            th.classList.add('sortable');
        });

        let sort = stored(name, headers) || homeSort;

        function valueOf(row, index, type) {
            const cell = row.cells[index];
            const text = cell.hasAttribute('data-sort-value') ? cell.dataset.sortValue : cell.textContent.trim();
            if (text === '') {
                return null;
            }
            if (type === 'num') {
                const number = Number(text);
                return Number.isFinite(number) ? number : null;
            }
            return text;
        }

        function apply() {
            headers.forEach(function (th) {
                if (th.dataset.sort) {
                    th.setAttribute('aria-sort', sort && keyOf(th) === sort.key ? sort.direction : 'none');
                }
            });
            const isOwnOrder = !sort || (homeSort && sort.key === homeSort.key && sort.direction === homeSort.direction);
            let ordered = rows;
            if (!isOwnOrder) {
                const index = headers.findIndex((th) => keyOf(th) === sort.key);
                const type = headers[index].dataset.sort;
                const sign = sort.direction === 'descending' ? -1 : 1;
                const position = new Map(rows.map((row, i) => [row, i]));
                const values = new Map(rows.map((row) => [row, valueOf(row, index, type)]));
                const withValue = rows.filter((row) => values.get(row) !== null);
                const withoutValue = rows.filter((row) => values.get(row) === null);
                withValue.sort(function (a, b) {
                    const first = values.get(a);
                    const second = values.get(b);
                    const order = type === 'num' ? first - second : collator.compare(first, second);
                    return sign * order || position.get(a) - position.get(b);
                });
                ordered = withValue.concat(withoutValue);
            }
            body.append(...ordered, ...others);
        }

        table.tHead.addEventListener('click', function (event) {
            const button = event.target.closest('button.sort-button');
            if (!button) {
                return;
            }
            const key = button.dataset.sortKey;
            const current = sort || homeSort;
            if (homeSort && key === homeSort.key) {
                const flipped = homeSort.direction === 'ascending' ? 'descending' : 'ascending';
                sort = current && current.key === key && current.direction === homeSort.direction
                    ? { key: key, direction: flipped } : homeSort;
            } else if (current && current.key === key && current.direction === 'ascending') {
                sort = { key: key, direction: 'descending' };
            } else if (current && current.key === key) {
                sort = homeSort;
            } else {
                sort = { key: key, direction: 'ascending' };
            }
            if (sort) {
                window.localStorage.setItem(STORAGE_PREFIX + name, JSON.stringify(sort));
            } else {
                window.localStorage.removeItem(STORAGE_PREFIX + name);
            }
            apply();
        });
        apply();
    }

    // A kept sort naming a column the table no longer has is dropped.
    function stored(name, headers) {
        let sort = null;
        try {
            sort = JSON.parse(window.localStorage.getItem(STORAGE_PREFIX + name));
        } catch (error) {
            return null;
        }
        const known = sort && headers.some((th) => th.dataset.sort && th.textContent.trim() === sort.key);
        return known && (sort.direction === 'ascending' || sort.direction === 'descending') ? sort : null;
    }

    document.querySelectorAll('table[data-sort-table]').forEach(enhance);
})();
