const card = document.getElementById(location.hash.slice(1));
const result = new URLSearchParams(location.search).get("result");
if (card?.matches(".connect-card") && ["connected", "failed"].includes(result)) {
    const message = card.querySelector(".connect-result");
    message.textContent = result === "connected"
        ? "Акаунт підключено."
        : "Не вдалося підключити акаунт. Перевірте вибраний профіль і спробуйте ще раз.";
    message.hidden = false;
    window.addEventListener("pageshow", () => message.focus(), {once: true});
}
