(function () {
    const grid = document.querySelector('[data-property-grid]');
    if (!grid) return;
    const applyFilters = initResults(grid);
    initFilters(document.querySelector('[data-catalog-filters]'), applyFilters);

    function initFilters(form, apply) {
        function updateOptions() {
            const types = Array.from(form.querySelectorAll('[name="propertyType"]:checked'), input => input.value);
            for (const input of form.querySelectorAll('[name="rooms"], [name="condition"]')) {
                input.disabled = !supportsOption(types, input);
                if (input.disabled) input.checked = false;
            }
            for (const details of form.querySelectorAll('.filter-multi')) {
                const summary = details.querySelector('summary span');
                const labels = Array.from(details.querySelectorAll('input:checked'), input => input.parentElement.textContent.trim());
                summary.textContent = labels.join(', ') || summary.dataset.empty;
            }
        }

        function readFilters() {
            const selected = {};
            for (const [name, value] of new FormData(form)) {
                if (value) selected[name] = selected[name] ? `${selected[name]},${value}` : value;
            }
            return selected;
        }

        function restoreFromUrl() {
            const params = new URLSearchParams(location.search);
            for (const field of form.elements) {
                if (!field.name) continue;
                if (field.type === 'checkbox') {
                    field.checked = params.getAll(field.name).flatMap(value => value.split(',')).includes(field.value);
                } else {
                    field.value = params.get(field.name) || field.dataset.default || '';
                }
            }
            updateOptions();
            apply(readFilters());
        }

        form.addEventListener('submit', event => {
            event.preventDefault();
            const selected = readFilters();
            history.pushState(null, '', `?${new URLSearchParams(selected)}`);
            apply(selected);
        });
        form.addEventListener('reset', event => {
            event.preventDefault();
            history.pushState(null, '', location.pathname);
            restoreFromUrl();
        });
        form.addEventListener('change', updateOptions);
        document.addEventListener('pointerdown', event => {
            for (const details of form.querySelectorAll('.filter-multi[open]')) {
                if (!details.contains(event.target)) details.open = false;
            }
        });
        form.addEventListener('keydown', event => {
            if (event.key !== 'Escape') return;
            const details = event.target.closest('.filter-multi');
            if (details) {
                details.open = false;
                details.querySelector('summary').focus();
            }
        });
        window.addEventListener('popstate', restoreFromUrl);
        restoreFromUrl();
    }

    function supportsOption(types, input) {
        if (!types.length) return true;
        if (input.name === 'rooms') return types.includes('APARTMENT');
        if (input.value === 'OLD_STOCK') return types.includes('HOUSE');
        return types.some(type => type !== 'LAND');
    }

    function initResults(grid) {
        const status = document.querySelector('[data-result-status]');
        const more = document.querySelector('[data-load-more]');
        const retry = document.querySelector('[data-retry]');
        const emptyMessage = 'За заданими параметрами об’єктів не знайдено. Спробуйте змінити фільтри.';
        let params, controller, cursor, total;

        function showStatus(message, {loading = false, failed = false} = {}) {
            status.textContent = message;
            grid.setAttribute('aria-busy', String(loading));
            more.hidden = !cursor || failed;
            more.disabled = loading;
            retry.hidden = !failed;
        }

        async function loadPage() {
            if (controller) return;
            controller = new AbortController();
            const {signal} = controller;
            showStatus('Завантажуємо оголошення…', {loading: true});
            try {
                const page = await Listings.list({...params, limit: 24, ...(cursor ? {cursor} : {})}, signal);
                if (signal.aborted) return;
                grid.insertAdjacentHTML('beforeend', page.items.map(window.propertyCard).join(''));
                total += page.items.length;
                cursor = page.nextCursor;
                showStatus(total ? `Показано оголошень: ${total}` : emptyMessage);
            } catch (error) {
                if (!signal.aborted) showStatus(error.message, {failed: true});
            } finally {
                if (!signal.aborted) controller = null;
            }
        }

        more.addEventListener('click', loadPage);
        retry.addEventListener('click', loadPage);

        return function applyFilters({propertyType, condition, rooms, ...filters}) {
            controller?.abort();
            controller = null;
            cursor = null;
            total = 0;
            grid.replaceChildren();

            if (Number(filters.priceMin || 0) > Number(filters.priceMax || Infinity)) {
                showStatus('Мінімальна ціна має бути не більшою за максимальну.');
                return;
            }
            params = filters;
            if (propertyType || condition || rooms) {
                const codes = Listings.typeCodes({propertyType, condition, rooms});
                if (!codes) {
                    showStatus(emptyMessage);
                    return;
                }
                params.typeOfRealty = codes;
            }
            loadPage();
        };
    }
})();
