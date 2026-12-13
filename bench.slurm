#!/bin/bash
#SBATCH --job-name=sootup-par
#SBATCH --partition=tiny
#SBATCH --nodes=1
#SBATCH --exclusive
#SBATCH --time=06:00:00
#SBATCH -o sootup-%j.out

# Whole node to ourselves (--exclusive), so no other job's load skews timing.
# Submit from the SootUp folder:   sbatch bench.slurm

cd /lfs/$USER/sootup/SootUp
source /lfs/$USER/sootup/lemhi_env.sh

# Thread counts: powers of two up to the logical CPU count, plus the physical core count.
N=$(nproc)
PHYS=$(lscpu -p=Core,Socket | grep -v '^#' | sort -u | wc -l)
LIST=""; T=1
while [ $T -lt $N ]; do LIST="$LIST$T,"; T=$((T*2)); done
LIST="$LIST$N"
case ",$LIST," in *",$PHYS,"*) ;; *) LIST="$LIST,$PHYS";; esac
LIST=$(echo $LIST | tr ',' '\n' | sort -n | uniq | paste -sd, -)
echo "node $(hostname): $N logical CPUs, $PHYS physical cores; threads $LIST"

MVN_FLAGS=-o REPEAT=${REPEAT:-3} bash run_projects.sh bench-jars \
  /lfs/$USER/sootup/results-$SLURM_JOB_ID "$LIST"
