# Vexa

Gravador de tela Android na resolução nativa do celular, feito pra rodar leve na hora da gravação e poupar o fps do jogo.

By @thianmatos

## A proposta

A maioria dos gravadores de tela pesa durante a gravação: o celular esquenta, o jogo engasga e a qualidade cai. O Vexa faz o caminho contrário. Ele codifica por hardware com bitrate alto, então durante a gravação o aparelho trabalha pouco e a imagem fica com qualidade máxima.

O custo dele é armazenamento. Pra manter essa qualidade, ele usa espaço temporário enquanto grava. Quando você para, o vídeo final entra na galeria e o temporário é apagado. Por isso o Vexa pede uma memória generosa sobrando no celular antes de gravar. Você escolhe o teto temporário em GB e o app mostra quanto tempo de vídeo aquele teto permite.

## O que ele faz

- Grava na resolução nativa e na proporção real do celular, vertical ou horizontal conforme o celular estiver
- Qualidade em 4 modos: Nativa 30 fps (padrão), Jogo fluido nativa 60 fps, FPS máximo com resolução reduzida a 75% e Full HD opcional com aviso de custo de fps
- Encoder com limite real de quadros entregues, sem B-frames, keyframe a cada 3 segundos e prioridade de tempo real, pra não processar quadro a mais e derrubar o jogo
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
- Atualização dentro do app: ele busca no GitHub uma vez por dia e o botão Buscar atualizações baixa e instala sem sair do Vexa. Quando termina, chega a notificação flutuante (heads-up, por cima da tela, não só na cortina) "Atualização concluída" com a nova versão; se o download ou a instalação falhar, ou a instalação for cancelada, chega flutuando "Atualização mal sucedida" e dá pra tentar de novo pelo app
- A gravação continua em segundo plano até a pessoa parar, inclusive ao girar o celular

## Limites honestos

- O Android pede a permissão de gravar a tela a cada gravação. Nenhum app legítimo pula isso.
- Tela de banco, streaming e janela segura aparece preta na gravação. É proteção do Android.
- Sem espaço livre generoso, não tem qualidade máxima. O app mostra o espaço livre e o tempo estimado antes de gravar.
- Som do sistema depende do aplicativo gravado permitir a captura interna. Jogo que bloqueia sai sem esse som, e o Vexa avisa na tela.

## Baixe só o oficial

Sempre baixe o Vexa pela página oficial: https://github.com/thianmatos/Vexa/releases

Baixando uma versão de fora, você pode estar instalando uma cópia alterada. Se alguém te mandou o APK por fora, apague e baixe do oficial.

## Versões

- v0.31: "Atualização concluída" e "Atualização mal sucedida" agora flutuam na tela (heads-up, com som e vibração), não ficam só na cortina de notificações. Canal de notificação novo e próprio pro resultado, em importância alta; o aviso discreto "versão disponível" continua sem flutuar. Se a pessoa baixar a importância desse canal nas configurações, ou estiver no Não Perturbe, o Android respeita isso e o aviso volta a ficar só na cortina. Gravação e áudio sem mudanças.

- v0.30: sistema de PNG do Nexo v0.29. Sapo, escrita Vexa e logo @thianmatos mantêm o tamanho visual normal em qualquer aparelho; o que se adapta à tela do celular, tablet ou TV é só a resolução em pixels das imagens, reamostradas com filtro até o tamanho final de cada tela, sem serrilhar e sem redesenhar a arte. Em paisagem com pouca altura, a abertura encolhe só o necessário pra não sobrepor o logo de baixo.

- v0.29: notificação de resultado da atualização. Ao concluir a instalação, o Android mostra "Atualização concluída" com a nova versão (toque abre o Vexa), mesmo sem abrir o app depois de atualizar. Se o download ou a instalação falhar, ou a instalação for cancelada, mostra "Atualização mal sucedida" e o APK baixado continua guardado pra tentar de novo. Nunca as duas juntas.

- v0.23: escrita Vexa da tela de abertura reduzida para a mesma proporção do Nexo, menor que o sapo.
- v0.22: sapo do topo reduzido para o tamanho do lobo do Nexo, com a escrita Vexa embaixo.
- v0.21: o Frogg agora se chama **Vexa**. Nome novo no app, no painel rápido, nas notificações, na pasta Movies/Vexa e nos arquivos Vexa_data_hora.mp4, com a escrita Vexa do autor na abertura (claro e escuro). Mesmo aplicativo, mesmo pacote e mesma assinatura: atualiza por cima sem desinstalar e sem perder as escolhas. Repositório renomeado para thianmatos/Vexa; o atualizador dentro do app aponta pro endereço novo.

- v0.20: correção do atraso e da qualidade do áudio do som do sistema. Alimentação de áudio restaurada como na v0.14 (leitura de 32 KB, prioridade padrão), nunca descarta amostra em silêncio, deslocamento medido até o primeiro quadro real do vídeo com silêncio físico no começo. Aprovado em campo na v0.19-teste (qualidade melhorou bastante, sincronia perfeita). Sem botão de diagnóstico, como na v0.14; Buscar atualizações é o último botão.

- v0.16: volta ao comportamento da v0.14. A rodada de economia de fps da v0.15 foi desfeita por completo (bitrate, encoder, keyframe, áudio, interface e processamento como na v0.14), porque o áudio ficou bugado. Sem botão Compartilhar diagnóstico, como na v0.14.

- v0.15: rodada de economia de fps desfeita na v0.16 (áudio bugado); não use.

- v0.14: removido o botão Compartilhar diagnóstico da tela principal. O registro interno continua existindo no aparelho, sem botão de compartilhamento. Buscar atualizações passa a ser o último botão da tela.

- v0.13: botão Vexa no painel rápido com o sapinho exato do app, escuro quando parado e branco quando gravando. Toque parado pede a permissão de captura e começa sem abrir a tela principal; toque gravando para sem abrir o app; durante o processamento, abre o app mostrando o estado. Acompanhar orientação agora segue o aplicativo exposto na tela (rotação lógica do display), não o sensor físico do celular: deitar o aparelho com app vertical não gera parte nova, e jogo que força horizontal grava horizontal. Diagnóstico registra a orientação exposta e a origem da troca.

- v0.11: botão Buscar atualizações com retorno visível: vira "Buscando atualização…" e desativa durante a busca, depois mostra no próprio botão se há atualização, se já está na versão mais recente ou se não deu pra buscar. Correções do diagnóstico v0.10: aviso de som mudo só quando nenhuma parte salva tem áudio (parte curta muda não apaga o som da parte principal) e validação de segmento por duração/dimensões, não por tamanho mínimo (fragmento inválido minúsculo é descartado em vez de acumular temporário, partes numeradas sem buraco).

- v0.10: correção do início que não começava. Diagnóstico de campo (19/12, bateria 2%) mostrou pedido de início sem encoder e sem erro: a entrada em primeiro plano ficava fora da proteção e uma recusa do Android derrubava o início calada. Agora todo o início é protegido, com tentativa só-projeção se o tipo microfone for recusado, trava contra pedido duplicado, status honesto na tela e erro completo no diagnóstico.
- v0.9: acompanhar rotação de verdade. Ao girar o celular, fecha o segmento atual e abre outro já nas dimensões da nova orientação (ex.: 540x1200 vira 1200x540), reusando a mesma captura, sem desligar o app e sem cortar o jogo. Partes salvas como parte 1, parte 2 na galeria. Correção do diagnóstico de campo em que o jogo horizontal ficava cortado no quadro vertical.

- v0.8: melhorias pra poupar o fps do jogo. Novo caminho MediaCodec com limite de quadros entregues ao encoder, sem B-frames, keyframe a cada 3 segundos e prioridade de tempo real, com MediaRecorder só como fallback. Novos modos Jogo fluido (nativa, 60 fps) e FPS máximo (resolução reduzida a 75%, no A06 540x1200). Áudio com buffers maiores e varredura de silêncio amostrada. Diagnóstico agora registra caminho do encoder, quadros, fps real e descartes estimados.

- v0.7: resolução nativa do celular como padrão (sem upscale, bitrate alto proporcional), Full HD opcional com aviso de custo de fps em jogo e processamento final acelerado em uma passada só direto pra galeria. Correção a partir do diagnóstico de campo: upscale 720x1600 para 1080x2400 a 32 Mbps derrubava o fps do jogo e o processamento levava mais de um minuto.

- v0.6: botão Compartilhar diagnóstico (txt com tudo o que ocorre no app), mensagem de boas-vindas só na primeira abertura, acompanhar rotação não desliga mais o app e a gravação continua em segundo plano até a pessoa parar.

- v0.5: gravação na proporção real do aparelho (sem faixa 16:9), áudio em 3 opções (som do sistema, microfone ou nenhum), barra de progresso do processamento ao salvar e By @thianmatos na base da abertura.
- v0.4: versão de teste das correções de proporção e áudio, não lançada.

- v0.3: lançamento no GitHub, mensagem de boas-vindas com a proposta e o custo em armazenamento, By @thianmatos na abertura, atualização dentro do app com checagem diária no GitHub e botão Buscar atualizações / Instalar atualização.
- v0.2: nome Vexa, seletor de tema Sistema/Claro/Escuro, abertura animada com o nome na fonte do autor.
- v0.1: primeira versão, gravação Full HD 30 fps, teto em GB, orientação, microfone, cronômetro.
