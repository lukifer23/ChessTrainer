package com.chesstrainer.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.chesstrainer.ui.components.ModernButton
import com.chesstrainer.ui.components.ModernCard
import com.chesstrainer.ui.components.ModernDialog
import com.chesstrainer.ui.theme.AccentBlue
import com.chesstrainer.ui.theme.AccentTeal
import com.chesstrainer.ui.theme.AccentViola
import com.chesstrainer.chess.*
import com.chesstrainer.data.GameEntity
import com.chesstrainer.data.GameRepository
import com.chesstrainer.data.GameResultEntity
import com.chesstrainer.data.PlayerOutcome
import com.chesstrainer.data.PlayerRatingEntity
import com.chesstrainer.engine.LeelaEngine
import com.chesstrainer.engine.StockfishEngine
import com.chesstrainer.engine.GGUFEngine
import com.chesstrainer.export.PgnExporter
import com.chesstrainer.utils.EngineType
import com.chesstrainer.utils.EloCalculator
import com.chesstrainer.utils.Settings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class GameMode {
    HUMAN_VS_ENGINE,
    ENGINE_VS_ENGINE,
    FREE_PLAY
}

fun shouldEngineMove(player: com.chesstrainer.chess.Color, mode: GameMode): Boolean {
    return when (mode) {
        GameMode.HUMAN_VS_ENGINE -> player != com.chesstrainer.chess.Color.WHITE // Human is white, engine is black
        GameMode.ENGINE_VS_ENGINE -> true // Both players are engines
        GameMode.FREE_PLAY -> false // Human vs human
    }
}

private fun requiresEngine(mode: GameMode): Boolean {
    return mode != GameMode.FREE_PLAY
}

private val stockfishDepthRatingTable = listOf(
    4 to 800,
    8 to 1100,
    12 to 1400,
    15 to 1600,
    18 to 1800,
    20 to 1950,
    22 to 2100,
    24 to 2250
)

private val leelaNodesRatingTable = listOf(
    100 to 900,
    500 to 1200,
    1000 to 1400,
    2000 to 1600,
    5000 to 1850,
    10000 to 2100,
    20000 to 2300
)

private fun ratingFromTable(setting: Int, table: List<Pair<Int, Int>>): Int {
    val sorted = table.sortedBy { it.first }
    return sorted.lastOrNull { setting >= it.first }?.second ?: sorted.first().second
}

@Composable
fun GameScreen(
    onNavigateToSettings: () -> Unit,
    onNavigateToAnalysis: () -> Unit,
    onNavigateToLessons: () -> Unit,
    onNavigateToScorecard: () -> Unit
) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val repository = remember { GameRepository(context.applicationContext) }
    val stockfishEngine = remember { StockfishEngine(context, settings) }
    val leelaEngine = remember { LeelaEngine(context, settings) }
    val ggufEngine = remember { GGUFEngine(context, settings) }

    var gameState by remember { mutableStateOf(GameState()) }
    var gameMode by remember { mutableStateOf(GameMode.HUMAN_VS_ENGINE) }
    var selectedSquare by remember { mutableStateOf<Square?>(null) }
    var availableMoves by remember { mutableStateOf<List<Move>>(emptyList()) }
    var lastMove by remember { mutableStateOf<Move?>(null) }
    var draggedPiece by remember { mutableStateOf<Square?>(null) }
    var showGameOverDialog by remember { mutableStateOf(false) }
    var gameOverMessage by remember { mutableStateOf("") }
    var showBoard by remember { mutableStateOf(false) }
    var gameStarted by remember { mutableStateOf(false) }
    var currentEngine by remember { mutableStateOf(settings.engineType) }
    var hasRecordedGame by remember { mutableStateOf(false) }
    var engineStartupError by remember { mutableStateOf<String?>(null) }
    var engineReady by remember { mutableStateOf(false) }
    var engineStartupInProgress by remember { mutableStateOf(false) }
    var engineStartupStatus by remember { mutableStateOf<String?>(null) }
    var engineInitAttempt by remember { mutableStateOf(0) }
    val timestampFormatter = remember { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()) }
    val coroutineScope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose {
            stockfishEngine.cleanup()
            leelaEngine.cleanup()
            ggufEngine.cleanup()
        }
    }

    fun makeMove(move: Move) {
        android.util.Log.d("GameScreen", "makeMove called with: $move")
        try {
            if (MoveValidator.isValidMove(gameState.board, move, gameState)) {
                android.util.Log.d("GameScreen", "Move is valid, updating game state")
                val oldGameState = gameState
                val newGameState = gameState.makeMove(move)
                gameState = newGameState
                lastMove = move
                selectedSquare = null
                availableMoves = emptyList()
                draggedPiece = null
                android.util.Log.d("GameScreen", "Game state updated. Current player was ${oldGameState.currentPlayer}, now ${newGameState.currentPlayer}")
            } else {
                android.util.Log.e("GameScreen", "Move is invalid: $move")
            }
        } catch (e: Exception) {
            android.util.Log.e("GameScreen", "Error making move", e)
            draggedPiece = null
        }
    }

    fun undoMove() {
        if (gameState.moveHistory.isEmpty() || gameState.isGameOver()) {
            return
        }

        val movesToReplay = gameState.moveHistory.dropLast(1)
        var restoredState = GameState()
        
        for (move in movesToReplay) {
            restoredState = restoredState.makeMove(move)
        }
        
        gameState = restoredState
        lastMove = movesToReplay.lastOrNull()
        selectedSquare = null
        availableMoves = emptyList()
        draggedPiece = null
    }

    fun startGameWithMode(mode: GameMode) {
        gameMode = mode
        currentEngine = settings.engineType
        gameStarted = true
        showBoard = true
        engineReady = !requiresEngine(mode)
        engineStartupError = null
        engineStartupStatus = null
        if (requiresEngine(mode)) {
            engineInitAttempt += 1
        }
    }

    fun handleEngineRequiredStart(mode: GameMode) {
        startGameWithMode(mode)
    }

    fun exportPgn() {
        coroutineScope.launch {
            val (whiteName, blackName) = when (gameMode) {
                GameMode.HUMAN_VS_ENGINE -> "Human" to currentEngine.name.lowercase().replace("_", " ").capitalize()
                GameMode.ENGINE_VS_ENGINE -> currentEngine.name.lowercase().replace("_", " ").capitalize() to
                    currentEngine.name.lowercase().replace("_", " ").capitalize()
                GameMode.FREE_PLAY -> "White" to "Black"
            }
            val eventName = when (gameMode) {
                GameMode.HUMAN_VS_ENGINE -> "Human vs Engine"
                GameMode.ENGINE_VS_ENGINE -> "Engine vs Engine"
                GameMode.FREE_PLAY -> "Free Play"
            }
            val opponentRating = when (gameMode) {
                GameMode.FREE_PLAY -> null
                GameMode.HUMAN_VS_ENGINE,
                GameMode.ENGINE_VS_ENGINE -> when (currentEngine) {
                    EngineType.STOCKFISH -> ratingFromTable(settings.stockfishDepth, stockfishDepthRatingTable)
                    EngineType.LEELA_CHESS_ZERO -> ratingFromTable(settings.leelaNodes, leelaNodesRatingTable)
                    EngineType.GGUF -> 1500 // Placeholder ELO for GGUF models
                }
            }
            val playerRating = repository.getLatestRating()?.ratingAfter ?: 1200
            val (whiteElo, blackElo) = when (gameMode) {
                GameMode.HUMAN_VS_ENGINE -> playerRating to opponentRating
                GameMode.ENGINE_VS_ENGINE -> opponentRating to opponentRating
                GameMode.FREE_PLAY -> null to null
            }
            val engineName = when (currentEngine) {
                EngineType.STOCKFISH -> stockfishEngine.getEngineName()
                EngineType.LEELA_CHESS_ZERO -> leelaEngine.getEngineName()
                EngineType.GGUF -> ggufEngine.getEngineName()
            } ?: currentEngine.name
            val engineVersion = if (gameMode == GameMode.FREE_PLAY) null else engineName
            val (whiteEngine, blackEngine) = when (gameMode) {
                GameMode.HUMAN_VS_ENGINE -> null to engineName
                GameMode.ENGINE_VS_ENGINE -> engineName to engineName
                GameMode.FREE_PLAY -> null to null
            }
            val pgnText = PgnExporter.export(
                gameState = gameState,
                whiteName = whiteName,
                blackName = blackName,
                event = "Chess Trainer - $eventName",
                site = "Android",
                timeControl = "No clock",
                whiteElo = whiteElo,
                blackElo = blackElo,
                whiteEngine = whiteEngine,
                blackEngine = blackEngine,
                engineVersion = engineVersion
            )
            val fileName = "chess_trainer_${timestampFormatter.format(Date())}.pgn"
            val file = File(context.cacheDir, fileName)
            file.writeText(pgnText)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/x-chess-pgn"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Chess Trainer PGN")
                putExtra(Intent.EXTRA_TEXT, "PGN export from Chess Trainer.")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Share PGN"))
        }
    }

    // Update available moves when selected square changes
    LaunchedEffect(selectedSquare, gameState) {
        availableMoves = if (selectedSquare != null) {
            try {
                MoveValidator.generateLegalMoves(gameState.board, gameState).filter { it.from == selectedSquare }
            } catch (e: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
    }

    // Handle game over
    LaunchedEffect(gameState.gameResult) {
        if (gameState.isGameOver()) {
            gameOverMessage = when (gameState.gameResult) {
                GameResult.WHITE_WINS -> "White wins!"
                GameResult.BLACK_WINS -> "Black wins!"
                GameResult.DRAW -> context.getString(com.chesstrainer.R.string.draw)
                else -> context.getString(com.chesstrainer.R.string.game_over)
            }
            showGameOverDialog = true
            if (!hasRecordedGame) {
                hasRecordedGame = true
                val moveList = MoveHistoryFormatter.formatMoveHistory(gameState)
                val outcome = when (gameState.gameResult) {
                    GameResult.WHITE_WINS -> PlayerOutcome.WIN
                    GameResult.BLACK_WINS -> PlayerOutcome.LOSS
                    GameResult.DRAW -> PlayerOutcome.DRAW
                    else -> PlayerOutcome.DRAW
                }
                val score = when (outcome) {
                    PlayerOutcome.WIN -> 1.0
                    PlayerOutcome.DRAW -> 0.5
                    PlayerOutcome.LOSS -> 0.0
                }
                val opponentRating = when (gameMode) {
                    GameMode.FREE_PLAY -> 1200
                    GameMode.HUMAN_VS_ENGINE,
                    GameMode.ENGINE_VS_ENGINE -> when (currentEngine) {
                        EngineType.STOCKFISH -> ratingFromTable(settings.stockfishDepth, stockfishDepthRatingTable)
                        EngineType.LEELA_CHESS_ZERO -> ratingFromTable(settings.leelaNodes, leelaNodesRatingTable)
                        EngineType.GGUF -> 1500
                    }
                }
                val timeControl = "No clock"
                val engineConfig = when (gameMode) {
                    GameMode.FREE_PLAY -> "None"
                    GameMode.HUMAN_VS_ENGINE,
                    GameMode.ENGINE_VS_ENGINE -> when (currentEngine) {
                        EngineType.STOCKFISH -> "Depth ${settings.stockfishDepth}"
                        EngineType.LEELA_CHESS_ZERO ->
                            "Nodes ${settings.leelaNodes} • Threads ${settings.lc0Threads} • ${settings.lc0Backend.uppercase()}"
                        EngineType.GGUF -> "Model: ${File(settings.ggufModelPath ?: "").name}"
                    }
                }
                val analysisDepth = when (gameMode) {
                    GameMode.FREE_PLAY -> "N/A"
                    GameMode.HUMAN_VS_ENGINE,
                    GameMode.ENGINE_VS_ENGINE -> when (currentEngine) {
                        EngineType.STOCKFISH -> "Depth ${settings.stockfishDepth}"
                        EngineType.LEELA_CHESS_ZERO -> "Nodes ${settings.leelaNodes}"
                        EngineType.GGUF -> "Time 5s"
                    }
                }
                val timestamp = System.currentTimeMillis()
                val latestRating = repository.getLatestRating()?.ratingAfter ?: 1200
                val engineName = when (currentEngine) {
                    EngineType.STOCKFISH -> stockfishEngine.getEngineName()
                    EngineType.LEELA_CHESS_ZERO -> leelaEngine.getEngineName()
                    EngineType.GGUF -> ggufEngine.getEngineName()
                } ?: currentEngine.name
                val engineVersion = if (gameMode == GameMode.FREE_PLAY) "N/A" else engineName
                val (whiteElo, blackElo) = when (gameMode) {
                    GameMode.HUMAN_VS_ENGINE -> latestRating to opponentRating
                    GameMode.ENGINE_VS_ENGINE -> opponentRating to opponentRating
                    GameMode.FREE_PLAY -> null to null
                }
                val updatedRating = EloCalculator.updateRating(
                    playerRating = latestRating,
                    opponentRating = opponentRating,
                    score = score
                )
                val delta = updatedRating - latestRating
                val engineLabel = if (gameMode == GameMode.FREE_PLAY) "NONE" else currentEngine.name

                repository.recordCompletedGame(
                    game = GameEntity(
                        playedAt = timestamp,
                        mode = gameMode.name,
                        engineType = engineLabel,
                        engineConfig = engineConfig,
                        engineVersion = engineVersion,
                        timeControl = timeControl,
                        analysisDepth = analysisDepth,
                        whiteElo = whiteElo,
                        blackElo = blackElo,
                        result = gameState.gameResult.name,
                        moves = moveList.joinToString(" "),
                        moveCount = gameState.moveHistory.size
                    ),
                    result = GameResultEntity(
                        outcome = outcome.name,
                        score = score,
                        analysisDepth = analysisDepth,
                        timeControl = timeControl,
                        whiteElo = whiteElo,
                        blackElo = blackElo,
                        engineVersion = engineVersion
                    ),
                    rating = PlayerRatingEntity(
                        ratingBefore = latestRating,
                        ratingAfter = updatedRating,
                        delta = delta,
                        recordedAt = timestamp
                    )
                )
            }
        }
    }

    // Initialize engines when needed
    LaunchedEffect(gameMode, currentEngine, engineInitAttempt) {
        if (!requiresEngine(gameMode)) {
            engineStartupInProgress = false
            engineStartupStatus = null
            engineReady = false
            return@LaunchedEffect
        }
        if (engineReady || engineStartupInProgress) {
            return@LaunchedEffect
        }

        engineStartupInProgress = true
        engineStartupError = null
        engineStartupStatus = "Preparing engine..."
        engineReady = false

        val result = when (currentEngine) {
            EngineType.STOCKFISH -> stockfishEngine.initialize { status: String ->
                coroutineScope.launch(Dispatchers.Main) {
                    engineStartupStatus = status
                }
            }
            EngineType.LEELA_CHESS_ZERO -> leelaEngine.initialize { status: String ->
                coroutineScope.launch(Dispatchers.Main) {
                    engineStartupStatus = status
                }
            }
            EngineType.GGUF -> ggufEngine.initialize { status: String ->
                coroutineScope.launch(Dispatchers.Main) {
                    engineStartupStatus = status
                }
            }
        }
        engineStartupInProgress = false
        result.onSuccess {
            engineReady = true
            engineStartupStatus = null
        }.onFailure { error ->
            engineReady = false
            engineStartupStatus = null
            engineStartupError = error.message ?: "Engine initialization failed."
        }
    }

    // Engine move logic using actual chess engines
    LaunchedEffect(gameState.currentPlayer, gameMode, currentEngine) {
        if (!gameState.isGameOver() && shouldEngineMove(gameState.currentPlayer, gameMode) && engineReady) {
            val engine = when (currentEngine) {
                EngineType.STOCKFISH -> stockfishEngine
                EngineType.LEELA_CHESS_ZERO -> leelaEngine
                EngineType.GGUF -> ggufEngine
            }

            // Add a small delay to prevent rapid successive calls and allow UI to update
            kotlinx.coroutines.delay(1000)

            android.util.Log.d("GameScreen", "Engine ${currentEngine} is thinking for ${gameState.currentPlayer}")
            engine.getBestMove(
                gameState = gameState,
                callback = { move ->
                    coroutineScope.launch(Dispatchers.Main) {
                        try {
                            android.util.Log.d("GameScreen", "Engine making move: $move")
                            makeMove(move)
                        } catch (e: Exception) {
                            // Handle any errors from makeMove on main thread
                            android.util.Log.e("GameScreen", "Error making engine move", e)
                        }
                    }
                },
                onError = { error ->
                    coroutineScope.launch(Dispatchers.Main) {
                        android.util.Log.e("GameScreen", "Engine error: ${error.message}")
                        engineStartupError = error.message ?: "Engine failed while thinking."
                        engineReady = false
                    }
                }
            )
        }
    }

    fun onDragStart(square: Square) {
        val piece = gameState.board.getPiece(square)
        if (piece != null && piece.color == gameState.currentPlayer) {
            draggedPiece = square
            selectedSquare = square
            // Calculate available moves for the dragged piece
            availableMoves = try {
                MoveValidator.generateLegalMoves(gameState.board, gameState).filter { it.from == square }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    fun onDragEnd(dropSquare: Square?) {
        if (draggedPiece == null) return

        if (dropSquare != null) {
            val dragMove = availableMoves.find { it.to == dropSquare }
            if (dragMove != null) {
                makeMove(dragMove)
            } else {
                // Invalid drop - reset drag state
                draggedPiece = null
                selectedSquare = null
                availableMoves = emptyList()
            }
        } else {
            // Dropped outside board - reset drag state
            draggedPiece = null
            selectedSquare = null
            availableMoves = emptyList()
        }
    }

    fun onSquareClick(square: Square) {
        if (draggedPiece != null) {
            // If we're dragging, handle as drop
            onDragEnd(square)
            return
        }

        val piece = gameState.board.getPiece(square)

        when {
            // If a square is already selected
            selectedSquare != null -> {
                val selectedMove = availableMoves.find { it.to == square }
                if (selectedMove != null) {
                    makeMove(selectedMove)
                } else if (piece != null && piece.color == gameState.currentPlayer) {
                    // Select different piece of same color
                    selectedSquare = square
                } else {
                    // Deselect
                    selectedSquare = null
                    availableMoves = emptyList()
                }
            }
            // If clicking on a piece of current player
            piece != null && piece.color == gameState.currentPlayer -> {
                selectedSquare = square
            }
            // If clicking on empty square or opponent piece
            else -> {
                selectedSquare = null
                availableMoves = emptyList()
            }
        }
    }

    if (!gameStarted) {
        // Game setup screen
        // Game setup screen
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "🎯 Chess Game Setup",
                style = MaterialTheme.typography.h4,
                color = MaterialTheme.colors.onBackground
            )

            Spacer(modifier = Modifier.height(48.dp))

            Text(
                text = "Choose your game mode:",
                style = MaterialTheme.typography.h6,
                color = MaterialTheme.colors.onBackground.copy(alpha = 0.8f)
            )

            Spacer(modifier = Modifier.height(32.dp))

            // Human vs Engine
            ModernButton(
                text = "🎮 Human vs ${settings.engineType.name.lowercase().replace("_", " ").capitalize()}",
                onClick = { handleEngineRequiredStart(GameMode.HUMAN_VS_ENGINE) },
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = AccentBlue
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Engine vs Engine
            ModernButton(
                text = "🤖 Engine vs Engine",
                onClick = { handleEngineRequiredStart(GameMode.ENGINE_VS_ENGINE) },
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = AccentViola
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Free Play
            ModernButton(
                text = "👥 Free Play (Two Players)",
                onClick = { startGameWithMode(GameMode.FREE_PLAY) },
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = AccentTeal
            )

            Spacer(modifier = Modifier.height(64.dp))

            // Bottom Navigation
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                TextButton(onClick = onNavigateToSettings) { Text("Settings") }
                TextButton(onClick = onNavigateToAnalysis) { Text("Analysis") }
                TextButton(onClick = onNavigateToLessons) { Text("Learn") }
                TextButton(onClick = onNavigateToScorecard) { Text("Scorecard") }
            }
        }
    } else if (showBoard) {
        // Interactive chess board
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colors.background)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colors.background)
            ) {
                // Top status bar
                ModernCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    backgroundColor = MaterialTheme.colors.surface
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Game mode and engine info
                        Column {
                            Text(
                                text = when (gameMode) {
                                    GameMode.HUMAN_VS_ENGINE -> "Human vs ${currentEngine.name.lowercase().replace("_", " ").capitalize()}"
                                    GameMode.ENGINE_VS_ENGINE -> "${currentEngine.name.lowercase().replace("_", " ").capitalize()} vs ${currentEngine.name.lowercase().replace("_", " ").capitalize()}"
                                    GameMode.FREE_PLAY -> "Detailed Free Play"
                                },
                                style = MaterialTheme.typography.subtitle1,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colors.onSurface
                            )
                            Text(
                                text = when (currentEngine) {
                                    EngineType.LEELA_CHESS_ZERO -> "Neural Network • ${settings.leelaNodes} nodes/move"
                                    EngineType.STOCKFISH -> "Traditional Engine • Depth ${settings.stockfishDepth}"
                                    EngineType.GGUF -> "GGUF Model • ${File(settings.ggufModelPath ?: "").name}"
                                },
                                style = MaterialTheme.typography.caption,
                                color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f)
                            )
                        }

                        // Action buttons
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(onClick = { undoMove() }, enabled = gameState.moveHistory.isNotEmpty() && !gameState.isGameOver()) {
                                Text("↶", fontSize = 20.sp)
                            }
                            IconButton(onClick = { exportPgn() }) {
                                Text("📄", fontSize = 20.sp)
                            }
                            IconButton(onClick = onNavigateToSettings) {
                                Text("⚙", fontSize = 20.sp)
                            }
                            IconButton(onClick = onNavigateToAnalysis) {
                                Text("📊", fontSize = 20.sp)
                            }
                        }
                    }
                }



                // Chess board container with proper centering
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ChessBoard(
                        gameState = gameState,
                        selectedSquare = selectedSquare,
                        availableMoves = availableMoves,
                        lastMove = lastMove,
                        draggedPiece = draggedPiece,
                        boardOrientation = settings.boardOrientation,
                        pieceTheme = settings.pieceTheme,
                        onSquareClick = ::onSquareClick,
                        onDragStart = ::onDragStart,
                        onDragEnd = ::onDragEnd,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Game status and controls
                ModernCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    backgroundColor = MaterialTheme.colors.surface
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                            // Current player indicator and status
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                val statusText = when {
                                    gameState.isGameOver() -> gameOverMessage
                                    gameState.currentPlayer == Color.WHITE -> androidx.compose.ui.res.stringResource(com.chesstrainer.R.string.white_to_move)
                                    else -> androidx.compose.ui.res.stringResource(com.chesstrainer.R.string.black_to_move)
                                }
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.h6,
                                    fontWeight = FontWeight.Bold,
                                    color = if (gameState.isGameOver()) AccentViola else MaterialTheme.colors.onSurface
                                )

                                if (try { MoveValidator.isKingInCheck(gameState.board, gameState.currentPlayer) } catch (e: Exception) { false }) {
                                    Text(
                                        text = androidx.compose.ui.res.stringResource(com.chesstrainer.R.string.check),
                                        color = MaterialTheme.colors.error,
                                        style = MaterialTheme.typography.body2,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }

                            // Game statistics
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = "Move ${gameState.fullMoveNumber}",
                                    style = MaterialTheme.typography.body2
                                )
                                Text(
                                    text = "${gameState.moveHistory.size} ply",
                                    style = MaterialTheme.typography.caption,
                                    color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        // Game control buttons
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            ModernButton(
                                text = "🔄 New Game",
                                onClick = {
                                    gameState = GameState()
                                    selectedSquare = null
                                    availableMoves = emptyList()
                                    lastMove = null
                                    draggedPiece = null
                                    hasRecordedGame = false
                                    if (requiresEngine(gameMode) && !engineReady) {
                                        engineStartupError = null
                                        engineStartupStatus = null
                                        engineInitAttempt += 1
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                backgroundColor = AccentBlue
                            )

                            OutlinedButton(
                                onClick = {
                                    gameStarted = false
                                    showBoard = false
                                    hasRecordedGame = false
                                    engineReady = false
                                    engineStartupError = null
                                    engineStartupStatus = null
                                },
                                modifier = Modifier.weight(1f).height(56.dp)
                            ) {
                                Text("⬅️ Back")
                            }
                        }
                    }
                }
            }

            if (requiresEngine(gameMode) && (!engineReady || engineStartupInProgress)) {
                val statusText = engineStartupStatus ?: "Preparing engine..."
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colors.background.copy(alpha = 0.9f))
                        .clickable { },
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier
                            .padding(24.dp)
                            .fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (engineStartupInProgress) {
                                CircularProgressIndicator()
                                Spacer(modifier = Modifier.height(12.dp))
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.body1,
                                fontWeight = FontWeight.Medium
                            )
                            engineStartupError?.let { error ->
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = error,
                                    color = MaterialTheme.colors.error,
                                    style = MaterialTheme.typography.body2
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                     OutlinedButton(onClick = {
                                         engineStartupError = null
                                         engineStartupStatus = null
                                         engineInitAttempt += 1
                                     }) {
                                         Text("Retry")
                                     }
                                     Button(onClick = {
                                         // Fallback to Free Play
                                         startGameWithMode(GameMode.FREE_PLAY)
                                     }) {
                                         Text("Use Free Play")
                                     }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Game over dialog
    if (showGameOverDialog) {
        AlertDialog(
            onDismissRequest = { showGameOverDialog = false },
            title = { Text("Game Over") },
            text = { Text(gameOverMessage) },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = {
                        showGameOverDialog = false
                        gameState = GameState()
                        selectedSquare = null
                        availableMoves = emptyList()
                        lastMove = null
                        draggedPiece = null
                        hasRecordedGame = false
                        if (requiresEngine(gameMode) && !engineReady) {
                            engineStartupError = null
                            engineStartupStatus = null
                            engineInitAttempt += 1
                        }
                    }) {
                        Text("New Game")
                    }
                }
            }
        )
    }

    engineStartupError?.let { errorMessage ->
        AlertDialog(
            onDismissRequest = { engineStartupError = null },
            title = { Text("Engine Startup Failed") },
            text = { Text(errorMessage) },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = {
                        engineStartupError = null
                    }) {
                        Text("Dismiss")
                    }
                    TextButton(onClick = {
                        engineStartupError = null
                        onNavigateToSettings()
                    }) {
                        Text("Open Settings")
                    }
                }
            }
        )
    }
}
