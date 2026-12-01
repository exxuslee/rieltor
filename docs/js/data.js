/* Єдиний клієнт каталогу. Дані оголошень зберігаються лише в backend. */
(function () {
    const configured = document.querySelector('meta[name="catalog-api"]')?.content;
    const base = configured || (['localhost', '127.0.0.1'].includes(location.hostname)
        ? 'http://localhost:8080' : 'https://api.rieltor.dpdns.org');
    const typeGroups = {
        APARTMENT: ['APARTMENT1', 'APARTMENT1+', 'APARTMENT2', 'APARTMENT2+', 'APARTMENT3', 'APARTMENT3+'],
        HOUSE: ['HOUSE', 'HOUSE+', 'HOUSE-'],
        DUPLEX: ['DUPLEX', 'DUPLEX+'],
        LAND: ['LAND']
    };
    const unfinishedTypes = new Set(['APARTMENT1', 'APARTMENT2', 'APARTMENT3', 'HOUSE', 'DUPLEX']);

    function selectedValues(value) {
        return Array.isArray(value) ? value : String(value).split(',').filter(Boolean);
    }

    function matchesCondition(code, condition) {
        switch (condition) {
            case 'RENOVATED': return code.endsWith('+');
            case 'UNFINISHED': return unfinishedTypes.has(code);
            case 'OLD_STOCK': return code.endsWith('-');
            default: return false;
        }
    }

    function typeCodes({propertyType = '', condition = '', rooms = ''} = {}) {
        const types = selectedValues(propertyType);
        const conditions = selectedValues(condition);
        const roomCounts = selectedValues(rooms);
        if (!types.length && !conditions.length && !roomCounts.length) return '';

        const groups = types.length ? types : roomCounts.length ? ['APARTMENT'] : Object.keys(typeGroups);
        const codes = groups.flatMap(group => typeGroups[group] || []);
        return codes.filter(code => {
            if (code === 'LAND') return types.includes('LAND');
            if (code.startsWith('APARTMENT') && roomCounts.length &&
                !roomCounts.some(room => code.startsWith(`APARTMENT${room}`))) return false;
            return !conditions.length || conditions.some(value => matchesCondition(code, value));
        }).join(',');
    }

    async function request(path, signal) {
        const response = await fetch(`${base}${path}`, {signal, headers: {Accept: 'application/json'}});
        if (!response.ok) {
            const error = new Error(response.status === 404 ? 'Об’єкт більше не доступний.' : 'Не вдалося завантажити оголошення. Спробуйте ще раз.');
            error.status = response.status;
            throw error;
        }
        return response.json();
    }

    window.Listings = {
        list: (params = {}, signal) => request(`/api/listings?${new URLSearchParams(params)}`, signal),
        one: (id, signal) => request(`/api/listings/${encodeURIComponent(id)}`, signal),
        types: {
            apartments: typeGroups.APARTMENT.join(','),
            houses: typeGroups.HOUSE.join(','),
            duplexes: typeGroups.DUPLEX.join(','),
            land: typeGroups.LAND.join(',')
        },
        typeCodes,
        telegramDate: item => {
            const timestamp = Number(item.timestamp);
            if (!Number.isFinite(timestamp) || timestamp <= 0) return null;
            const date = new Date(timestamp);
            if (!Number.isFinite(date.getTime())) return null;
            return {
                iso: date.toISOString(), text: new Intl.DateTimeFormat('uk-UA', {
                    timeZone: 'Europe/Kyiv', day: '2-digit', month: '2-digit', year: 'numeric',
                    hour: '2-digit', minute: '2-digit', hourCycle: 'h23'
                }).format(date)
            };
        },
        programs: {EOSELIA: 'єОселя', VOUCHER: 'Ваучер', CERTIFICATE: 'Сертифікат', POSTANOVA: 'Постанова'},
        price: item => `${Number(item.price).toLocaleString('uk-UA', {maximumFractionDigits: 2})} $`,
        pricePerSquareMeter: item => {
            const price = Number(item.price);
            const area = Number(item.area);
            if (!Number.isFinite(price) || !Number.isFinite(area) || price <= 0 || area <= 0) return '';
            return `${Math.round(price / area).toLocaleString('uk-UA')} $/м²`;
        },
        escape: value => String(value ?? '').replace(/[&<>"']/g, char => ({
            '&': '&amp;',
            '<': '&lt;',
            '>': '&gt;',
            '"': '&quot;',
            "'": '&#39;'
        }[char]))
    };
})();
