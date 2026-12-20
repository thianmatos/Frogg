# Frogg

Gravador de tela Android na resolução nativa do celular, feito pra rodar leve na hora da gravação e poupar o fps do jogo.

By @thianmatos

## A proposta

A maioria dos gravadores de tela pesa durante a gravação: o celular esquenta, o jogo engasga e a qualidade cai. O Frogg faz o caminho contrário. Ele codifica por hardware com bitrate leve durante a gravação e deixa o trabalho pesado (juntar áudio, validar e salvar na galeria) pra depois que você para, então o aparelho trabalha pouco na hora do jogo.

O custo dele é armazenamento. Pra manter essa qualidade, ele usa espaço temporário enquanto grava. Quando você para, o vídeo final entra na galeria e o temporário é apagado. Por isso o Frogg pede uma memória generosa sobrando no celular antes de gravar. Você escolhe o teto temporário em GB e o app mostra quanto tempo de vídeo aquele teto permite.

## O que ele faz

- Grava na resolução nativa e na proporção real do celular, vertical ou horizontal conforme o celular estiver
- Qualidade em 4 modos: Nativa 30 fps (padrão), Jogo fluido nativa 60 fps, FPS máximo com resolução reduzida a 75% e Full HD opcional com aviso de custo de fps
- Encoder com limite real de quadros entregues, sem B-frames, keyframe a cada 5 segundos, bitrate variável e prioridade de tempo real, pra não processar quadro a mais e derrubar o jogo
- Durante a gravação ele fica quieto: interface atualiza 1 vez por segundo, verificações internas são espaçadas e o áudio usa buffers grandes. Juntar áudio, validar e salvar na galeria só acontece depois de parar, com barra de progresso
- Processamento final em uma passada só: com som do sistema, junta áudio e vídeo direto na galeria, sem copiar o arquivo duas vezes
- Reconhece a orientação e deixa você escolher: travar na orientação do início ou acompanhar a orientação do aplicativo exposto na tela (não o giro físico do celular)
- Cronômetro grande mostra o tempo da gravação e congela no tempo final
- Teto temporário escolhido por você (5, 10, 15, 20 ou 30 GB) com o tempo estimado na tela
- Ao bater no teto, para e salva sozinho
- O temporário só some depois que o vídeo final é validado e entra na galeria
- Áudio em 3 opções: gravar som do sistema, gravar microfone ou não gravar áudio
- Barra de progresso mostra o processamento do vídeo ao salvar (juntar áudio, validar e mandar pra galeria)
- Botão no painel rápido do Android pra ligar e desligar a gravação
- Tema claro, escuro ou seguindo o sistema, com o sapo trocando junto
- Atualização dentro do app: ele busca no GitHub uma vez por dia e o botão Buscar atualizações baixa e instala sem sair do Frogg
- A gravação continua em segundo plano até a pessoa parar, inclusive ao girar o celular

## Limites honestos

- O Android pede a permissão de gravar a tela a cada gravação. Nenhum app legítimo pula isso.
- Tela de banco, streaming e janela segura aparece preta na gravação. É proteção do Android.
- Sem espaço livre generoso, a gravação longa não cabe. O app mostra o espaço livre e o tempo estimado antes de gravar.
- Som do sistema depende do aplicativo gravado permitir a captura interna. Jogo que bloqueia sai sem esse som, e o Frogg avisa na tela.

## Baixe só o oficial

Sempre baixe o Frogg pela página oficial: https://github.com/thianmatos/Frogg/releases

Baixando uma versão de fora, você pode estar instalando uma cópia alterada. Se alguém te mandou o APK por fora, apague e baixe do oficial.

## Versões

- v0.15: rodada pra poupar ainda mais o fps de quem está jogando, respeitando a proposta do app: leve durante, pesado depois. Bitrates menores em todos os modos (no A06: nativa ~14,2 para ~10,7 Mbps, jogo fluido ~18,5 para ~13,9 Mbps, FPS máximo ~8 para ~6 Mbps, Full HD 32 para 24 Mbps), encoder em bitrate variável em vez de constante, keyframe a cada 5 segundos em vez de 3, buffers de áudio maiores, interface atualizando 1 vez por segundo e verificações internas espaçadas (teto a cada 2 segundos, registro interno a cada ~10 segundos, orientação do aplicativo exposto continua pelo listener do display com verificação de segurança a cada 1 segundo). Juntar áudio, validar e salvar na galeria continua só depois de parar, agora com prioridade menor pra não roubar fps se a pessoa voltar pro jogo durante o processamento. Trocas honestas: um pouco menos de folga de qualidade em movimento muito rápido, busca no vídeo um pouco menos fina e processamento final podendo levar um pouco mais se o jogo estiver aberto. Resolução, modos de qualidade, orientação do aplicativo exposto, botão do painel e atualização dentro do app não mudaram.

- v0.14: removido o botão Compartilhar diagnóstico da tela principal. O registro interno continua existindo no aparelho, sem botão de compartilhamento. Buscar atualizações passa a ser o último botão da tela.

- v0.13: botão Frogg no painel rápido com o sapinho exato do app, escuro quando parado e branco quando gravando. Toque parado pede a permissão de captura e começa sem abrir a tela principal; toque gravando para sem abrir o app; durante o processamento, abre o app mostrando o estado. Acompanhar orientação agora segue o aplicativo exposto na tela (rotação lógica do display), não o sensor físico do celular: deitar o aparelho com app vertical não gera parte nova, e jogo que força horizontal grava horizontal. Diagnóstico registra a orientação exposta e a origem da troca.

- v0.11: botão Buscar atualizações com retorno visível: vira "Buscando atualização…" e desativa durante a busca, depois mostra no próprio botão se há atualização, se já está na versão mais recente ou se não deu pra buscar. Correções do diagnóstico v0.10: aviso de som mudo só quando nenhuma parte salva tem áudio (parte curta muda não apaga o som da parte principal) e validação de segmento por duração/dimensões, não por tamanho mínimo (fragmento inválido minúsculo é descartado em vez de acumular temporário, partes numeradas sem buraco).

- v0.10: correção do início que não começava. Diagnóstico de campo (19/12, bateria 2%) mostrou pedido de início sem encoder e sem erro: a entrada em primeiro plano ficava fora da proteção e uma recusa do Android derrubava o início calada. Agora todo o início é protegido, com tentativa só-projeção se o tipo microfone for recusado, trava contra pedido duplicado, status honesto na tela e erro completo no diagnóstico.
- v0.9: acompanhar rotação de verdade. Ao girar o celular, fecha o segmento atual e abre outro já nas dimensões da nova orientação (ex.: 540x1200 vira 1200x540), reusando a mesma captura, sem desligar o app e sem cortar o jogo. Partes salvas como parte 1, parte 2 na galeria. Correção do diagnóstico de campo em que o jogo horizontal ficava cortado no quadro vertical.

- v0.8: melhorias pra poupar o fps do jogo. Novo caminho MediaCodec com limite de quadros entregues ao encoder, sem B-frames, keyframe a cada 3 segundos e prioridade de tempo real, com MediaRecorder só como fallback. Novos modos Jogo fluido (nativa, 60 fps) e FPS máximo (resolução reduzida a 75%, no A06 540x1200). Áudio com buffers maiores e varredura de silêncio amostrada. Diagnóstico agora registra caminho do encoder, quadros, fps real e descartes estimados.

- v0.7: resolução nativa do celular como padrão (sem upscale, bitrate alto proporcional), Full HD opcional com aviso de custo de fps em jogo e processamento final acelerado em uma passada só direto pra galeria. Correção a partir do diagnóstico de campo: upscale 720x1600 para 1080x2400 a 32 Mbps derrubava o fps do jogo e o processamento levava mais de um minuto.

- v0.6: botão Compartilhar diagnóstico (txt com tudo o que ocorre no app), mensagem de boas-vindas só na primeira abertura, acompanhar rotação não desliga mais o app e a gravação continua em segundo plano até a pessoa parar.

- v0.5: gravação na proporção real do aparelho (sem faixa 16:9), áudio em 3 opções (som do sistema, microfone ou nenhum), barra de progresso do processamento ao salvar e By @thianmatos na base da abertura.
- v0.4: versão de teste das correções de proporção e áudio, não lançada.

- v0.3: lançamento no GitHub, mensagem de boas-vindas com a proposta e o custo em armazenamento, By @thianmatos na abertura, atualização dentro do app com checagem diária no GitHub e botão Buscar atualizações / Instalar atualização.
- v0.2: nome Frogg, seletor de tema Sistema/Claro/Escuro, abertura animada com o nome na fonte do autor.
- v0.1: primeira versão, gravação Full HD 30 fps, teto em GB, orientação, microfone, cronômetro.
