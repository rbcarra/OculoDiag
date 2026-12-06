# Estimulador DPAR — Digispark (ATtiny85)

Definido em 2026-12-06. Firmware: `DPAR_Digispark.ino` (ATTinyCore, placa "ATtiny85 (Micronucleus / Digispark)", 16.5 MHz).

## Hardware
- Digispark fica num compartimento abaixo do headset, com o USB exposto (só alimentação). Os LEDs da placa ficam fora do headset.
- P0 → 1k → BC337 → 2 LEDs brancos OD; P1 → 1k → BC337 → 2 LEDs brancos OE (LED da placa em P1 pisca junto = retorno para o operador).
- P3/P4 (USB) e P5 (reset) não usados.
- Câmeras do OculoDiag confirmadas enxergando luz visível (2026-12-06): sincronia é óptica, sem LED IR marcador.

## Botão de ação + 2 chaves de modo, tudo em P2 (A1)
Divisor: +5V → botão → Rt 10k → nó P2. Do nó para o GND: R0 100k (fixo), SW1 + R1 18k, SW2 + R2 10k; 100 nF de P2 ao GND.
Botão solto = 0 V (repouso). Modo lido no instante do aperto.

| SW1 | SW2 | P2 | ADC | Modo | Código |
|---|---|---|---|---|---|
| off | off | 4,55 V | ~930 | completo (39 s) | 4 flashes |
| on | off | 3,02 V | ~618 | trials 1 s: OD, OE, OD, OE | 2 flashes |
| off | on | 2,38 V | ~487 | trials 8 s: OD, OE | 3 flashes |
| on | on | 1,88 V | ~385 | manual: ambos acesos enquanto apertado | nenhum |

Limiares: <190 repouso; <436 manual; <552 8 s; <774 1 s; acima completo. Pior caso com resistores de 5%: faixas separadas por > 50 contagens.

## Protocolo óptico (para implementar no OculoDiag)
Modos automáticos: código de início → 10 s de escuro (recuperação + basal) → protocolo (t = 0 no acendimento do 1º passo). Apertar o botão durante a execução aborta.

Código de início: N flashes BILATERAIS de 100 ms aceso / 150 ms apagado. Nenhum passo de protocolo dura < 1 s.

Protocolo completo: OD/OE/OD/OE 1 s, escuro 5 s, OD 8 s, OE 8 s, ambos 5 s, escuro 5 s, OD/OE/OD/OE 1 s.

## Lado do OculoDiag (a fazer)
- Modo armado com buffer circular; ao detectar o código, salvar a partir do buffer.
- Detector: pulsos curtos (≤ ~150 ms) simultâneos nas duas câmeras, intervalos ≤ ~250 ms; contar pulsos até > 1 s de escuro → identifica o protocolo (2/3/4).
- Modo manual não tem código: tratar como evento livre (ex.: calibração com luxímetro); um toque < 150 ms isolado não deve disparar nada (exige ≥ 2 pulsos).
- Segmentar a gravação pelos degraus de luminância e conferir contra a tabela do protocolo; divergência = execução abortada ou ruído.
