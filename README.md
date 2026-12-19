# Frogg

Gravador de tela Android em Full HD 30 fps, feito pra rodar leve na hora da gravação.

By @thianmatos

## A proposta

A maioria dos gravadores de tela pesa durante a gravação: o celular esquenta, o jogo engasga e a qualidade cai. O Frogg faz o caminho contrário. Ele codifica por hardware com bitrate alto, então durante a gravação o aparelho trabalha pouco e a imagem fica com qualidade máxima.

O custo dele é armazenamento. Pra manter essa qualidade, ele usa espaço temporário enquanto grava. Quando você para, o vídeo final entra na galeria e o temporário é apagado. Por isso o Frogg pede uma memória generosa sobrando no celular antes de gravar. Você escolhe o teto temporário em GB e o app mostra quanto tempo de vídeo aquele teto permite.

## O que ele faz

- Grava em Full HD 30 fps, vertical ou horizontal conforme o celular estiver
- Reconhece a orientação e deixa você escolher: travar na orientação do início ou acompanhar a rotação
- Cronômetro grande mostra o tempo da gravação e congela no tempo final
- Teto temporário escolhido por você (5, 10, 15, 20 ou 30 GB) com o tempo estimado na tela
- Ao bater no teto, para e salva sozinho
- O temporário só some depois que o vídeo final é validado e entra na galeria
- Microfone ligado ou desligado
- Botão no painel rápido do Android pra ligar e desligar a gravação
- Tema claro, escuro ou seguindo o sistema, com o sapo trocando junto
- Atualização dentro do app: ele busca no GitHub uma vez por dia e o botão Buscar atualizações baixa e instala sem sair do Frogg

## Limites honestos

- O Android pede a permissão de gravar a tela a cada gravação. Nenhum app legítimo pula isso.
- Tela de banco, streaming e janela segura aparece preta na gravação. É proteção do Android.
- Sem espaço livre generoso, não tem qualidade máxima. O app mostra o espaço livre e o tempo estimado antes de gravar.
- Áudio interno de jogo ainda não entrou. Por enquanto é microfone ou silêncio.

## Baixe só o oficial

Sempre baixe o Frogg pela página oficial: https://github.com/thianmatos/Frogg/releases

Baixando uma versão de fora, você pode estar instalando uma cópia alterada. Se alguém te mandou o APK por fora, apague e baixe do oficial.

## Versões

- v0.3: lançamento no GitHub, mensagem de boas-vindas com a proposta e o custo em armazenamento, By @thianmatos na abertura, atualização dentro do app com checagem diária no GitHub e botão Buscar atualizações / Instalar atualização.
- v0.2: nome Frogg, seletor de tema Sistema/Claro/Escuro, abertura animada com o nome na fonte do autor.
- v0.1: primeira versão, gravação Full HD 30 fps, teto em GB, orientação, microfone, cronômetro.
