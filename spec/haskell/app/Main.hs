-- | grassfs: the GrassFS reference model's test runner and test-disk maker.
--
-- > grassfs test             run the QuickCheck properties
-- > grassfs disks DIR        write the test disks (*.ops, *.img, *.manifest) to DIR
-- > grassfs check DIR        re-run every *.ops script in DIR and compare
module Main (main) where

import Control.Monad (forM_, unless)
import Data.Bits (xor)
import qualified Data.ByteString as B
import qualified Data.ByteString.Char8 as BC
import Data.Char (isHexDigit, digitToInt)
import Data.List (isPrefixOf, isSuffixOf, sort)
import Data.Word (Word64)
import GrassFS.Image
import GrassFS.Model
import GrassFS.Types
import Numeric (showHex)
import System.Directory (listDirectory)
import System.Environment (getArgs)
import System.Exit (exitFailure)
import System.FilePath ((</>), replaceExtension, takeBaseName)
import Test.QuickCheck

main :: IO ()
main = do
  args <- getArgs
  case args of
    ["test"] -> runProperties
    ["disks", dir] -> writeDisks dir
    ["check", dir] -> checkDisks dir
    _ -> putStrLn "usage: grassfs test | grassfs disks DIR | grassfs check DIR" >> exitFailure

------------------------------------------------------------------------------
-- Test-disk scripts. The Kotlin tests read the same format.
--
-- > format sectorSize=512 clusterShift=0 copies=2 clusters=64 label=GRASSY
-- > mkdir /docs 1000
-- > write /readme.txt 1001 hex:48690a
-- > write /data.bin 1002 pattern:2000:7
-- > delete /data.bin
-- > rmdir /docs
-- > rename /a.txt /docs/b.txt
--
-- pattern:LEN:SEED makes LEN bytes where byte i is (SEED * 131 + i * 31) mod 251.

data Script = Script Geometry [Op]

parseScript :: String -> Script
parseScript src = case filter (not . ignorable) (lines src) of
  (f : rest) -> Script (parseFormat (words f)) (map (parseOp . words) rest)
  [] -> error "empty script"
  where
    ignorable l = null (words l) || "#" `isPrefixOf` dropWhile (== ' ') l

parseFormat :: [String] -> Geometry
parseFormat ("format" : kvs) = foldl set defaultGeometry kvs
  where
    set g kv = case break (== '=') kv of
      ("sectorSize", _ : v) -> g {gSectorSize = read v}
      ("clusterShift", _ : v) -> g {gClusterShift = read v}
      ("copies", _ : v) -> g {gTableCopies = read v}
      ("clusters", _ : v) -> g {gClusterCount = read v}
      ("label", _ : v) -> g {gLabel = BC.pack v}
      _ -> error ("bad format field " ++ kv)
parseFormat w = error ("expected format line, got " ++ unwords w)

parseOp :: [String] -> Op
parseOp ["mkdir", p, t] = Mkdir (parsePath p) (read t)
parseOp ["write", p, t, content] = Write (parsePath p) (parseContent content) (read t)
parseOp ["delete", p] = Delete (parsePath p)
parseOp ["rmdir", p] = Rmdir (parsePath p)
parseOp ["rename", a, b] = Rename (parsePath a) (parsePath b)
parseOp w = error ("bad script line: " ++ unwords w)

parseContent :: String -> B.ByteString
parseContent s
  | "hex:" `isPrefixOf` s = B.pack (pairs (drop 4 s))
  | "pattern:" `isPrefixOf` s = case break (== ':') (drop 8 s) of
      (len, _ : seed) -> pattern (read len) (read seed)
      _ -> error "bad pattern"
  | otherwise = error ("bad content " ++ s)
  where
    pairs (a : b : rest) | isHexDigit a && isHexDigit b = fromIntegral (digitToInt a * 16 + digitToInt b) : pairs rest
    pairs [] = []
    pairs _ = error "bad hex"

pattern :: Int -> Int -> B.ByteString
pattern len seed = B.pack [fromIntegral ((seed * 131 + i * 31) `mod` 251) | i <- [0 .. len - 1]]

hexOf :: B.ByteString -> String
hexOf = concatMap byte . B.unpack
  where
    byte w = let s = showHex w "" in if length s == 1 then '0' : s else s

runScript :: Script -> Either String (Disk, Tree)
runScript (Script g ops) = do
  disk <- either (Left . show) Right (applyOps ops (format g))
  tree <- either (Left . show) Right (applyAll ops emptyTree)
  decoded <- decode disk
  unless (decoded == tree) (Left "image and model disagree")
  Right (disk, tree)

-- | FNV-1a, 64-bit: a checksum simple enough to write identically in Kotlin.
fnv1a :: B.ByteString -> Word64
fnv1a = B.foldl' step 0xcbf29ce484222325
  where
    step h b = (h `xor` fromIntegral b) * 0x100000001b3

manifest :: Tree -> String
manifest t = unlines (map line (listing t))
  where
    line (p, Folder _ time _) = unwords ["folder", showPath p, show time]
    line (p, File _ bytes time) =
      unwords ["file", showPath p, show (B.length bytes), show time, pad16 (showHex (fnv1a bytes) "")]
    pad16 s = replicate (16 - length s) '0' ++ s

------------------------------------------------------------------------------
-- The test disks

welcome :: B.ByteString
welcome = BC.pack "Welcome to grassyOS.\r\nType DIR to see this disk.\r\n"

scripts :: [(String, String)]
scripts =
  [ ( "empty"
    , unlines
        [ "# A freshly formatted disk."
        , "format sectorSize=512 clusterShift=0 copies=2 clusters=64 label=GRASSY"
        ]
    )
  , ( "sample"
    , unlines $
        [ "# Folders, deletes that free clusters for reuse, renames, moves,"
        , "# a folder that grows past one cluster, and a rewritten file."
        , "format sectorSize=512 clusterShift=0 copies=2 clusters=64 label=GRASSY"
        , "mkdir /docs 1000"
        , "write /README.TXT 1001 hex:" ++ hexOf welcome
        , "write /docs/notes.txt 1002 pattern:1300:1"
        , "write /big.bin 1003 pattern:2000:2"
        , "delete /big.bin"
        , "write /after.txt 1004 pattern:700:3"
        , "rename /README.TXT /readme.txt"
        , "rename /docs/notes.txt /notes.txt"
        ]
          ++ [ "write /docs/f" ++ show i ++ " " ++ show (1004 + i) ++ " pattern:100:" ++ show i
             | i <- [1 .. 9 :: Int]
             ]
          ++ [ "delete /docs/f3"
             , "write /docs/f10 1020 pattern:50:10"
             , "mkdir /docs/sub 1021"
             , "rmdir /docs/sub"
             , "write /after.txt 1022 pattern:1100:4"
             , "write /empty.txt 1023 hex:"
             ]
    )
  , ( "geometry"
    , unlines
        [ "# 1024-byte sectors, two sectors per cluster, one table copy."
        , "format sectorSize=1024 clusterShift=1 copies=1 clusters=40 label=WIDE"
        , "mkdir /a 2000"
        , "mkdir /a/b 2001"
        , "write /a/b/deep.bin 2002 pattern:5000:5"
        , "write /top.bin 2003 pattern:2048:6"
        , "rename /a/b/deep.bin /deep.bin"
        ]
    )
  ]

writeDisks :: FilePath -> IO ()
writeDisks dir = forM_ scripts $ \(name, src) ->
  case runScript (parseScript src) of
    Left err -> putStrLn (name ++ ": " ++ err) >> exitFailure
    Right (disk, tree) -> do
      writeFile (dir </> name ++ ".ops") src
      B.writeFile (dir </> name ++ ".img") (dBytes disk)
      writeFile (dir </> name ++ ".manifest") (manifest tree)
      putStrLn ("wrote " ++ name ++ " (" ++ show (B.length (dBytes disk)) ++ " bytes)")

checkDisks :: FilePath -> IO ()
checkDisks dir = do
  files <- sort . filter (".ops" `isSuffixOf`) <$> listDirectory dir
  forM_ files $ \f -> do
    src <- readFile (dir </> f)
    img <- B.readFile (dir </> replaceExtension f "img")
    man <- readFile (dir </> replaceExtension f "manifest")
    case runScript (parseScript src) of
      Left err -> putStrLn (f ++ ": " ++ err) >> exitFailure
      Right (disk, tree) -> do
        unless (dBytes disk == img) (putStrLn (f ++ ": image bytes differ") >> exitFailure)
        unless (manifest tree == man) (putStrLn (f ++ ": manifest differs") >> exitFailure)
        unless (fmap dBytes (fromBytes img) == Right img) (putStrLn (f ++ ": superblock does not read back") >> exitFailure)
        putStrLn ("ok " ++ takeBaseName f)

------------------------------------------------------------------------------
-- Properties

smallGeometry :: Geometry
smallGeometry = defaultGeometry {gClusterCount = 24}

genName :: Gen Name
genName =
  frequency
    [ (20, elements (map BC.pack ["a", "A", "b", "c.txt", "C.TXT", "docs", "Docs", "x"]))
    , (10, elements (map (BC.pack . ('n' :) . show) [1 .. 12 :: Int]))
    , (1, elements (map BC.pack ["", ".", "..", "*", "a?", replicate 41 'n']))
    , (1, pure (BC.pack (replicate 40 'L')))
    ]

genPath :: Gen Path
genPath = do
  n <- frequency [(1, pure 0), (6, pure 1), (4, pure 2), (2, pure 3)]
  vectorOf n genName

genOp :: Gen Op
genOp =
  frequency
    [ (3, Mkdir <$> genPath <*> genTime)
    , (6, Write <$> genPath <*> genBytes <*> genTime)
    , (2, Delete <$> genPath)
    , (1, Rmdir <$> genPath)
    , (2, Rename <$> genPath <*> genPath)
    ]
  where
    genTime = choose (0, 2 ^ (40 :: Int))
    genBytes = do
      len <- frequency [(1, pure 0), (4, choose (1, 600)), (2, choose (500, 3000))]
      seed <- choose (0, 250)
      pure (pattern len seed)

newtype Ops = Ops [Op] deriving (Show)

instance Arbitrary Ops where
  arbitrary = Ops <$> listOf genOp
  shrink (Ops os) = map Ops (shrinkList (const []) os)

-- | The image and the model agree after every step: same errors, same tree.
-- When the image runs out of space and the model (which has no size limit)
-- does not, both stay as they were.
prop_imageMatchesModel :: Ops -> Property
prop_imageMatchesModel (Ops ops) =
  let (result, grew, full) = go ops (format smallGeometry) emptyTree False False
   in classify grew "a folder grew" $
        classify full "the disk filled up" $
          either (`counterexample` False) (const (property True)) result
  where
    go [] disk tree g f
      | decode disk == Right tree = (Right (), g, f)
      | otherwise = (Left "final decode differs", g, f)
    go (o : os) disk tree g f = case (apply o tree, applyOp o disk) of
      (Left e1, Left e2)
        | e1 == e2 -> go os disk tree g f
        | otherwise -> (Left (show o ++ ": model " ++ show e1 ++ ", image " ++ show e2), g, f)
      (_, Left DiskFull) -> go os disk tree g True
      (Right tree', Right disk') -> case decode disk' of
        Left err -> (Left (show o ++ ": " ++ err), g, f)
        Right t
          | t /= tree' -> (Left (show o ++ ": trees differ"), g, f)
          | otherwise -> go os disk' tree' (g || folderGrew disk disk') f
      (r1, r2) -> (Left (show o ++ ": model " ++ show (fmap (const ()) r1) ++ ", image " ++ show (fmap (const ()) r2)), g, f)

-- | True when an operation added a cluster to a folder that already existed.
folderGrew :: Disk -> Disk -> Bool
folderGrew before after = folderClusters after > folderClusters before + newFolders
  where
    newFolders = folderCount after - folderCount before

-- | A disk's bytes read back to the same disk.
prop_roundTrip :: Ops -> Property
prop_roundTrip (Ops ops) =
  let disk = runIgnoringErrors ops (format smallGeometry)
   in fromBytes (dBytes disk) === Right disk

-- | Deleting everything gives back every cluster but the root's.
prop_deleteFreesAll :: [Int] -> Property
prop_deleteFreesAll sizes =
  let names = [BC.pack ("f" ++ show i) | i <- [1 .. length sizes']]
      sizes' = take 8 (map ((`mod` 2000) . abs) sizes)
      writes = [Write [n] (pattern s 1) 0 | (n, s) <- zip names sizes']
      deletes = [Delete [n] | n <- names]
   in case applyOps (writes ++ deletes) (format smallGeometry) of
        Left e -> counterexample (show e) False
        Right d -> length [() | c <- [3 .. gClusterCount smallGeometry + 1], fatAt d c /= B.replicate 4 0] === 0
  where
    fatAt d c = B.take 4 (B.drop (512 + 4 * fromIntegral c) (dBytes d))

runIgnoringErrors :: [Op] -> Disk -> Disk
runIgnoringErrors [] d = d
runIgnoringErrors (o : os) d = runIgnoringErrors os (either (const d) id (applyOp o d))

runProperties :: IO ()
runProperties = do
  results <-
    mapM
      (\(name, p) -> putStrLn ("== " ++ name) >> quickCheckWithResult stdArgs {maxSuccess = 2000} p)
      [ ("image matches model", property prop_imageMatchesModel)
      , ("bytes round-trip", property prop_roundTrip)
      , ("delete frees every cluster", property prop_deleteFreesAll)
      ]
  unless (all isSuccess results) exitFailure
